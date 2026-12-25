package dev.propelmc.cli.instant

import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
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
 * taken for kept, unless [RunsOnce] knows better. So a method that a library only calls once is
 * still patched for nothing where nobody has said so there.
 */
internal class CallGraph(classes: Collection<ClassNode>, private val mainClass: String) {
  private val classes = classes.associateBy { it.name }
  private val declared =
      this.classes.mapValues { (_, type) -> type.methods.map { it.name + it.desc }.toSet() }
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

  /** What a library may call at any time: lambdas, methods of an interface, objects by type. */
  private val givenAway = mutableSetOf<MethodId>()
  private val givenTypes = mutableSetOf<String>()

  /** Types of what a method hands to somebody who runs it once: who does it, by the type. */
  private val passedToRun = mutableMapOf<String, MutableSet<MethodId>>()
  private val passedToThreads = mutableSetOf<String>()

  /** What a method has run later, a single time. */
  private val later = mutableSetOf<Pair<MethodId, MethodId>>()

  /** The same, but maybe for as long as the plugin runs. */
  private val threads = mutableSetOf<MethodId>()

  private val starts: Map<MethodId, String>

  /** All that may run again. */
  private val again: Set<MethodId>

  /** What the start of the plugin leads to, with where it began. */
  private val atStart: Map<MethodId, String>

  init {
    for (type in classes) for (method in type.methods) scan(type, method)
    for ((implemented, lambda) in kept) {
      if (implemented.owner in givenTypes || implemented in givenAway) givenAway += lambda
      if (implemented.owner in passedToThreads) threads += lambda
      val callers = callersOf[implemented].orEmpty() + passedToRun[implemented.owner].orEmpty()
      callers.forEach { called(it, setOf(lambda)) }
    }
    val called = calls.flatMap { (from, to) -> to - from }.toSet()
    val methods = classes.flatMap { type -> type.methods.map { type to it } }
    starts = methods.mapNotNull { (type, method) -> startOf(type, method, called) }.toMap()
    givenAway += reach(threads) { it !in starts }.keys.flatMap(::calledInLoops)
    val roots = methods.filter { (type, method) -> mayBeCalled(type, method, called) }
    val ids = roots.map { (type, method) -> idOf(type, method) }
    val running = reach(ids + givenAway) { it !in starts }.keys
    // One that has itself run once more, and again after that.
    val restarting = later.filter { (from, task) -> from in reach(listOf(task)) { it !in running } }
    again = running + reach(restarting.map { it.second }) { it !in starts }.keys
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
    val isEnd = NOT_AT_START.any { method.name.contains(it, ignoreCase = true) }
    return when {
      method.name == CLINIT -> id to "a static initializer"
      method.name == INIT && isPlugin(type) -> id to "the plugin's constructor"
      isPlugins && (method.name in LIFECYCLE || isLibrarys && !isEnd) ||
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
   * server's as well and none of the plugin's own methods has [called] it. That says nothing about
   * a command, nor about a task that the server has as well.
   */
  private fun mayBeCalled(type: ClassNode, method: MethodNode, called: Set<MethodId>): Boolean {
    if (Fingerprints.hasDeveloperAnnotations(method)) return true
    // It only has the `suspend fun` go on that made it.
    if (type.superName == SUSPENDED) return false
    return when {
      idOf(type, method) !in called ->
          method.name in OF_OBJECT || supertypes.getValue(type.name).any { it !in classes }
      method.name in COMMAND && isPlugin(type) -> true
      else -> (method.name in COMMAND || method.name in TASK) && isGiven(type)
    }
  }

  private fun isGiven(type: ClassNode) =
      type.name in givenTypes || supertypes.getValue(type.name).any(givenTypes::contains)

  // ── Calls ───────────────────────────────────────────────────────────

  private fun called(from: MethodId, whom: Set<MethodId>) {
    calls.getOrPut(from, ::mutableSetOf) += whom
  }

  private fun scan(type: ClassNode, method: MethodNode) {
    val from = idOf(type, method)
    val handovers = Handovers(type.name, method, ::isOfLibrary)
    val steps = method.instructions.filterIsInstance<MethodInsnNode>()
    val atTheEnd = threadsForTheEnd(steps, handovers)
    val takers = mutableMapOf<InvokeDynamicInsnNode, MutableList<Taker>>()
    for (step in steps) {
      val targets = calls(from, step)
      val taker = Taker(step, isOwn = targets.isNotEmpty(), isForTheEnd = step in atTheEnd)
      if (!taker.isOwn) startsTask(from, step, handovers)
      for (argument in handovers.to(step)) {
        for (lambda in argument.lambdas) takers.getOrPut(lambda, ::mutableListOf) += taker
        if (!taker.isOwn) handsOver(from, argument, taker)
      }
    }
    for (step in method.instructions.filterIsInstance<InvokeDynamicInsnNode>()) {
      for (taker in takers[step] ?: listOf(null)) made(from, step, taker)
    }
  }

  /** The method that something is handed to. */
  private class Taker(call: MethodInsnNode, val isOwn: Boolean, isForTheEnd: Boolean) {
    val isOnce = !isForTheEnd && RunsOnce.isOnce(call.owner, call.name)
    val isLater = RunsOnce.isLater(call.owner, call.name)
    val isThread = RunsOnce.isThread(call.owner, call.name)
  }

  /** `addShutdownHook(new Thread(…))`: the constructors' calls among [steps]. */
  private fun threadsForTheEnd(
      steps: List<MethodInsnNode>,
      handovers: Handovers,
  ): List<MethodInsnNode> {
    val hooks = steps.filter { it.name == SHUTDOWN_HOOK }.flatMap(handovers::to)
    if (hooks.isEmpty()) return emptyList()
    return steps.filter { step ->
      val made = handovers.receiverOf(step)
      step.name == INIT && made != null && hooks.any { made in it.from }
    }
  }

  /** The plugin's own methods that [step] can come to. */
  private fun calls(from: MethodId, step: MethodInsnNode): Set<MethodId> {
    val to = MethodId(step.owner, step.name, step.desc)
    callersOf.getOrPut(to, ::mutableSetOf) += from
    val isExact = step.opcode == Opcodes.INVOKESPECIAL || step.opcode == Opcodes.INVOKESTATIC
    return targetsOf(to, isExact).also { called(from, it) }
  }

  /** `new Import().runTaskLater(…)`: a task or a thread that is a class of the plugin's. */
  private fun startsTask(from: MethodId, step: MethodInsnNode, handovers: Handovers) {
    val type = handovers.receiverOf(step)?.desc ?: step.owner
    if (type !in classes) return
    val libraries = supertypes.getValue(type).filter { it !in classes }
    if (libraries.any { RunsOnce.isLater(it, step.name) }) {
      val isThread = libraries.any { RunsOnce.isThread(it, step.name) }
      runsOnce(from, bodiesOf(type), isLater = true, isThread)
    } else if (step.name.startsWith(TIMER)) givenTypes += type
  }

  /** Whether a library can do something with an object of the class [type], or has it run. */
  private fun isOfLibrary(type: String) =
      type == THREAD || supertypes[type].orEmpty().any { it !in classes }

  /** `run` of an object of the class [type]. */
  private fun bodiesOf(type: String) = targetsOf(MethodId(type, "run", "()V"), isExact = false)

  private fun runsOnce(
      from: MethodId,
      bodies: Set<MethodId>,
      isLater: Boolean,
      isThread: Boolean,
  ) {
    called(from, bodies)
    if (isLater) later += bodies.map { from to it }
    if (isThread) threads += bodies
  }

  /** What becomes of an [argument] for a library's method, but for a lambda. */
  private fun handsOver(from: MethodId, argument: Handovers.Argument, taker: Taker) {
    for (type in argument.new.filter(classes::containsKey)) {
      if (taker.isOnce) runsOnce(from, bodiesOf(type), taker.isLater, taker.isThread)
      else givenTypes += type
    }
    if (!argument.isOther) return
    if (!taker.isOnce) givenTypes += argument.types
    else {
      argument.types.forEach { passedToRun.getOrPut(it, ::mutableSetOf) += from }
      if (taker.isThread) passedToThreads += argument.types
    }
  }

  /**
   * [from] makes a lambda for [taker], or something else that names a method. Null if nobody gets
   * it, as it is put somewhere or returned.
   */
  private fun made(from: MethodId, step: InvokeDynamicInsnNode, taker: Taker?) {
    for (handle in step.bsmArgs.filterIsInstance<Handle>()) {
      val body = MethodId(handle.owner, handle.name, handle.desc)
      callersOf.getOrPut(body, ::mutableSetOf) += from // For `Runnable::run`.
      val lambdas = targetsOf(body, isExact = handle.tag == Opcodes.H_INVOKESTATIC)
      when {
        step.isLambda && (taker == null || taker.isOwn) -> {
          val type = Type.getReturnType(step.desc).internalName
          val implemented = MethodId(type, step.name, (step.bsmArgs[0] as Type).descriptor)
          kept += lambdas.map { implemented to it }
        }
        step.isLambda && taker != null && taker.isOnce ->
            runsOnce(from, lambdas, taker.isLater, taker.isThread)
        else -> givenAway += lambdas + body
      }
    }
  }

  /** What a [method] that runs in a thread calls in loops: one that has long begun gets there. */
  private fun calledInLoops(method: MethodId): Set<MethodId> {
    val node = classes.getValue(method.owner).methods.first { it.name + it.desc == method.key }
    return callsInLoops(node.instructions).flatMap { targetsOf(it, isExact = false) }.toSet()
  }

  /** The plugin's methods that a call of [method] can come to, or the one if it [isExact]. */
  private fun targetsOf(method: MethodId, isExact: Boolean): Set<MethodId> {
    if (method.owner !in classes) return emptySet()
    val types =
        listOf(method.owner) + if (isExact) emptyList() else subtypes[method.owner].orEmpty()
    return types.mapNotNull { inherited(it, method) }.toSet()
  }

  /** The [method] that an object of the class [type] has: its own, or the nearest one above it. */
  private fun inherited(type: String, method: MethodId): MethodId? {
    val seen = mutableSetOf<String>()
    var types = listOf(type)
    while (types.isNotEmpty()) {
      types
          .find { method.key in declared[it].orEmpty() }
          ?.let {
            return method.copy(owner = it)
          }
      types = types.mapNotNull(classes::get).flatMap(::parentsOf).filter(seen::add)
    }
    return null
  }

  private val MethodId.key
    get() = name + desc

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
    private const val THREAD = "java/lang/Thread"
    private const val SHUTDOWN_HOOK = "addShutdownHook"

    /** How all those of a `BukkitRunnable` begin that run it again and again. */
    private const val TIMER = "runTaskTimer"

    private val LIFECYCLE = setOf("onEnable", "onLoad", "onEnableAsync", "onLoadAsync")

    /** What is in the names that base classes have for the other end. */
    private val NOT_AT_START = setOf("disable", "stop", "shutdown", "unload", "reload")

    /** A `suspend fun` without parameters. MCCoroutine's plugins start with some. */
    private const val SUSPENDING = "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"

    /** What kotlinc makes a class of for each `suspend fun` that can really pause. */
    private const val SUSPENDED = "kotlin/coroutines/jvm/internal/ContinuationImpl"

    /** What Paper calls as the server starts, by who says so. */
    private val BEFORE_THE_SERVER =
        mapOf(
            "io/papermc/paper/plugin/bootstrap/PluginBootstrap" to
                setOf(INIT, "bootstrap", "createPlugin"),
            "io/papermc/paper/plugin/loader/PluginLoader" to setOf(INIT, "classloader"),
        )

    private val OF_OBJECT = setOf("toString", "equals", "hashCode")

    private val TASK = setOf("run", "execute")
    private val COMMAND = setOf("onCommand", "onTabComplete")
  }
}
