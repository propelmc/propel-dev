package dev.propelmc.cli.instant

import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/** One method of the plugin. */
internal data class MethodId(val owner: String, val name: String, val desc: String)

/**
 * Who calls whom in a plugin's own [classes], to tell what only runs as the plugin starts: a patch
 * of that changes nothing on a server where it has started.
 *
 * A method runs again if anything leads to it that the server may call at any time ([mayBeCalled]):
 * an event handler, a command, a lambda that somebody keeps. A lambda that goes to a library is
 * taken for kept, unless [AT_ONCE] or [THREADS] knows better. So a method that a library only calls
 * once, as with `by lazy`, is still patched for nothing.
 */
internal class CallGraph(classes: Collection<ClassNode>, private val mainClass: String) {
  private val classes = classes.associateBy { it.name }
  private val supertypes = this.classes.mapValues { (_, type) -> supertypesOf(type) }
  private val subtypes =
      supertypes
          .flatMap { (type, above) -> above.map { it to type } }
          .groupBy({ it.first }, { it.second })

  /** Whom each method calls. */
  private val calls = mutableMapOf<MethodId, MutableSet<MethodId>>()

  /** Who calls the method of an interface, be it the plugin's or not. */
  private val callersOf = mutableMapOf<MethodId, MutableSet<MethodId>>()

  /** Lambdas that the plugin hands to its own code, or puts somewhere, by what they implement. */
  private val kept = mutableListOf<Pair<MethodId, MethodId>>()

  /** Types of lambdas that a method gives away without having made them. */
  private val passedOn = mutableSetOf<String>()

  /** The same to somebody who runs them once: who does it, by the lambdas' type. */
  private val passedToRun = mutableMapOf<String, MutableSet<MethodId>>()
  private val givenAway = mutableSetOf<MethodId>()

  /** What runs a single time, but maybe for as long as the plugin does. */
  private val threads = mutableSetOf<MethodId>()

  private val starts: Map<MethodId, String>

  /** All that may run again. */
  private val again: Set<MethodId>

  /** What the start of the plugin leads to, with where it began. */
  private val atStart: Map<MethodId, String>

  init {
    for (type in classes) for (method in type.methods) scan(type, method)
    givenAway += threads.flatMap(::calledInLoops)
    for ((implemented, lambda) in kept) {
      if (implemented.owner in passedOn) givenAway += lambda
      val callers = callersOf[implemented].orEmpty() + passedToRun[implemented.owner].orEmpty()
      callers.forEach { calls.getOrPut(it, ::mutableSetOf) += lambda }
    }
    val called = calls.flatMap { (from, to) -> to - from }.toSet()
    val methods = classes.flatMap { type -> type.methods.map { type to it } }
    starts = methods.mapNotNull { (type, method) -> startOf(type, method, called) }.toMap()
    val roots = methods.filter { (type, method) -> mayBeCalled(type, method, called) }
    again =
        reach(roots.map { (type, method) -> idOf(type, method) } + givenAway) { it !in starts }.keys
    atStart = reach(starts.keys) { true }
  }

  /** Whether [method] of the class [owner] is what starts the plugin. */
  fun isStart(owner: String, method: MethodNode): Boolean =
      MethodId(owner, method.name, method.desc) in starts

  /** What alone leads to [method] of the class [owner] if that won't run again, or null. */
  fun onlyFrom(owner: String, method: MethodNode): String? {
    val id = MethodId(owner, method.name, method.desc)
    return if (id in again) null else atStart[id]
  }

  // ── What the server calls ───────────────────────────────────────────

  /** With what it is called for the user. */
  private fun startOf(
      type: ClassNode,
      method: MethodNode,
      called: Set<MethodId>,
  ): Pair<MethodId, String>? {
    val id = idOf(type, method)
    val outside = supertypes.getValue(type.name).filter { it !in classes }
    val isPlugins = isPlugin(type) && (method.desc == "()V" || method.desc == SUSPENDING)
    // The base class is a library's, with names of its own that nobody here knows.
    val isLibrarys = JAVA_PLUGIN !in outside && type.superName != OBJECT && id !in called
    return when {
      method.name == CLINIT -> id to "a static initializer"
      method.name == INIT && isPlugin(type) -> id to "the plugin's constructor"
      isPlugins && (method.name in LIFECYCLE || isLibrarys && method.name != ON_DISABLE) ||
          outside.any { method.name in BEFORE_THE_SERVER[it].orEmpty() } -> id to method.name
      else -> null
    }
  }

  /** The main class, those above it, and whatever else is a plugin. */
  private fun isPlugin(type: ClassNode) =
      type.name == mainClass ||
          mainClass in subtypes[type.name].orEmpty() ||
          JAVA_PLUGIN in supertypes.getValue(type.name)

  /**
   * Whether the server may call it at any time. By its annotation, or as the type is one of the
   * server's as well and none of the plugin's own methods has [called] it.
   */
  private fun mayBeCalled(type: ClassNode, method: MethodNode, called: Set<MethodId>): Boolean {
    if (Fingerprints.hasDeveloperAnnotations(method)) return true
    if (idOf(type, method) in called) return false
    return method.name in OF_OBJECT || supertypes.getValue(type.name).any { it !in classes }
  }

  // ── Calls ───────────────────────────────────────────────────────────

  private fun scan(type: ClassNode, method: MethodNode) {
    val from = idOf(type, method)
    val code = method.instructions.toList()
    val takers = mutableSetOf<Pair<MethodInsnNode, String>>()
    code.forEachIndexed { at, step ->
      when (step) {
        is InvokeDynamicInsnNode -> {
          val made = Type.getReturnType(step.desc).className.replace('.', '/')
          val taker = takerOf(made, code.drop(at + 1))
          if (taker != null) takers += taker to made
          made(from, step, made, taker)
        }
        is MethodInsnNode -> {
          val to = MethodId(step.owner, step.name, step.desc)
          callersOf.getOrPut(to, ::mutableSetOf) += from
          val isExact = step.opcode == Opcodes.INVOKESPECIAL || step.opcode == Opcodes.INVOKESTATIC
          calls.getOrPut(from, ::mutableSetOf) += targetsOf(to, isExact)
          // `new Import().runTaskLater(…)`: a task or a thread that is a class of the plugin's.
          supertypes[step.owner]
              .orEmpty()
              .find { runsOnce(it, step.name) }
              ?.let {
                val run = targetsOf(MethodId(step.owner, "run", "()V"), isExact = false)
                calls.getValue(from) += run
                if (isThread(it, step.name)) threads += run
              }
        }
      }
    }
    for (call in code.filterIsInstance<MethodInsnNode>()) {
      if (call.owner in classes) continue
      val types = typesOf(call.desc).filter { (call to it) !in takers }
      if (!runsOnce(call.owner, call.name)) passedOn += types
      else for (type in types) passedToRun.getOrPut(type, ::mutableSetOf) += from
    }
  }

  /** The next call that takes a [type], which is as good as always the one that a lambda is for. */
  private fun takerOf(type: String, code: List<Any>): MethodInsnNode? =
      code.filterIsInstance<MethodInsnNode>().find { type in typesOf(it.desc) }

  private fun typesOf(desc: String) =
      Type.getArgumentTypes(desc).filter { it.sort == Type.OBJECT }.map { it.internalName }

  /** [from] makes a lambda of the type [type], or something else that names a method. */
  private fun made(
      from: MethodId,
      step: InvokeDynamicInsnNode,
      type: String,
      taker: MethodInsnNode?,
  ) {
    val isLambda = step.bsm.owner == LAMBDAS
    val isKept = isLambda && (taker == null || taker.owner in classes)
    for (handle in step.bsmArgs.filterIsInstance<Handle>()) {
      val body = MethodId(handle.owner, handle.name, handle.desc)
      val lambdas = targetsOf(body, isExact = handle.tag == Opcodes.H_INVOKESTATIC)
      when {
        isKept -> {
          val implemented = MethodId(type, step.name, (step.bsmArgs[0] as Type).descriptor)
          kept += lambdas.map { implemented to it }
        }
        isLambda && taker != null && runsOnce(taker.owner, taker.name) -> {
          calls.getOrPut(from, ::mutableSetOf) += lambdas
          if (isThread(taker.owner, taker.name)) threads += lambdas
        }
        else -> givenAway += lambdas
      }
    }
  }

  /** Whether what [method] of [type] is given runs at once, or later but a single time. */
  private fun runsOnce(type: String, method: String) =
      isAmong(AT_ONCE, type, method) || isThread(type, method)

  private fun isThread(type: String, method: String) = isAmong(THREADS, type, method)

  private fun isAmong(takers: Map<String, Set<String>>, type: String, method: String) =
      takers.any { (types, names) ->
        type.startsWith(types) && (names.isEmpty() || method in names)
      }

  /** A thread that has long begun still comes to these. */
  private fun calledInLoops(thread: MethodId): Set<MethodId> {
    val type = classes.getValue(thread.owner)
    val code = type.methods.first { idOf(type, it) == thread }.instructions
    val loops =
        code.filterIsInstance<JumpInsnNode>().map { code.indexOf(it.label)..code.indexOf(it) }
    return code
        .filter { step -> loops.any { code.indexOf(step) in it } }
        .flatMap { step ->
          when (step) {
            is MethodInsnNode -> listOf(MethodId(step.owner, step.name, step.desc))
            is InvokeDynamicInsnNode ->
                step.bsmArgs.filterIsInstance<Handle>().map { MethodId(it.owner, it.name, it.desc) }
            else -> emptyList()
          }
        }
        .flatMap { targetsOf(it, isExact = false) }
        .toSet()
  }

  /** The plugin's methods that a call of [method] can come to, or the one if it [isExact]. */
  private fun targetsOf(method: MethodId, isExact: Boolean): Set<MethodId> {
    if (method.owner !in classes) return emptySet()
    fun declares(type: String) =
        classes[type]?.methods.orEmpty().any { it.name == method.name && it.desc == method.desc }
    val above =
        generateSequence(listOf(method.owner)) { types ->
          types.mapNotNull(classes::get).flatMap(::parentsOf).ifEmpty { null }
        }
    val own = above.firstNotNullOfOrNull { types -> types.find(::declares) }
    val below = if (isExact) emptySet() else subtypes[method.owner].orEmpty().filter(::declares)
    return (listOfNotNull(own) + below).map { method.copy(owner = it) }.toSet()
  }

  /** What [from] leads to, each with what [starts] calls the first of it. */
  private fun reach(
      from: Collection<MethodId>,
      isOnTheWay: (MethodId) -> Boolean,
  ): Map<MethodId, String> {
    val found = from.filter(isOnTheWay).associateWithTo(mutableMapOf()) { starts[it].orEmpty() }
    val next = ArrayDeque(found.keys)
    while (next.isNotEmpty()) {
      val method = next.removeFirst()
      for (called in calls[method].orEmpty().filter(isOnTheWay)) {
        if (found.putIfAbsent(called, found.getValue(method)) == null) next += called
      }
    }
    return found
  }

  // ── Types ───────────────────────────────────────────────────────────

  private fun idOf(type: ClassNode, method: MethodNode) =
      MethodId(type.name, method.name, method.desc)

  private fun parentsOf(type: ClassNode) = listOfNotNull(type.superName) + type.interfaces

  /** Without `Object`. Of those that are not the plugin's, only the first is known. */
  private fun supertypesOf(type: ClassNode): Set<String> {
    val found = mutableSetOf<String>()
    fun add(node: ClassNode) {
      for (parent in parentsOf(node)) {
        if (parent != OBJECT && found.add(parent)) classes[parent]?.let(::add)
      }
    }
    add(type)
    return found
  }

  companion object {
    const val CLINIT = "<clinit>"
    const val INIT = "<init>"
    private const val OBJECT = "java/lang/Object"
    private const val JAVA_PLUGIN = "org/bukkit/plugin/java/JavaPlugin"
    private const val LAMBDAS = "java/lang/invoke/LambdaMetafactory"

    private const val ON_DISABLE = "onDisable"
    private val LIFECYCLE = setOf("onEnable", "onLoad", "onEnableAsync", "onLoadAsync")

    /** A `suspend fun` without parameters. MCCoroutine's plugins start with some. */
    private const val SUSPENDING = "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"

    /** What Paper calls as the server starts, by who says so. */
    private val BEFORE_THE_SERVER =
        mapOf(
            "io/papermc/paper/plugin/bootstrap/PluginBootstrap" to
                setOf(INIT, "bootstrap", "createPlugin"),
            "io/papermc/paper/plugin/loader/PluginLoader" to setOf(INIT, "classloader"),
        )

    private val OF_OBJECT = setOf("toString", "equals", "hashCode")

    /** Who runs a lambda now or soon, and then lets go of it. All methods where empty. */
    private val AT_ONCE =
        mapOf(
            "java/util/stream/" to emptySet(),
            "java/util/Optional" to emptySet(),
            "java/" to
                setOf(
                    "forEach",
                    "removeIf",
                    "replaceAll",
                    "sort",
                    "compute",
                    "computeIfAbsent",
                    "computeIfPresent",
                    "merge",
                ),
            "org/bukkit/scheduler/" to
                setOf(
                    "runTask",
                    "runTaskLater",
                    "scheduleSyncDelayedTask",
                ),
            // Commands and the like, which the server asks for as it starts.
            "io/papermc/paper/plugin/lifecycle/" to setOf("registerEventHandler", "newHandler"),
        )

    /** The same off the server's thread, where one may loop for as long as the plugin runs. */
    private val THREADS =
        mapOf(
            "java/lang/Thread" to setOf(INIT, "start", "unstarted", "startVirtualThread"),
            "java/util/concurrent/CompletableFuture" to emptySet(),
            "java/util/concurrent/" to setOf("execute", "submit", "schedule"),
            "org/bukkit/scheduler/" to
                setOf(
                    "runTaskAsynchronously",
                    "runTaskLaterAsynchronously",
                    "scheduleAsyncDelayedTask",
                ),
            // Of the four, only one is off the server's thread. The names are the same.
            "io/papermc/paper/threadedregions/scheduler/" to
                setOf("run", "runDelayed", "runNow", "execute"),
        )
  }
}
