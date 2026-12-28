package dev.propelmc.cli.testing

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.ipc.Chunks
import dev.propelmc.cli.ipc.CompanionWire
import dev.propelmc.cli.ipc.NotRunning
import dev.propelmc.cli.ipc.PullDeltaRequest
import dev.propelmc.cli.sync.BundleReader
import dev.propelmc.cli.sync.BundleWriter
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.sync.stampOf
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A server's inside, as far as a session can tell: it takes files, loads the world and the plugin,
 * patches classes and gives its files back, each by its logical path.
 */
internal class FakeCompanion(
    token: String,
    private val events: MutableList<String>,
    private val behavior: Behavior,
) : AutoCloseable {

  /** A problem is what the companion answers with. */
  class Behavior(
      val loadProblem: String? = null,
      val worldProblem: String? = null,
      val swapProblem: String? = null,
      val pushProblem: String? = null,
      val installProblem: String? = null,
      val pullProblem: String? = null,
      /** What happens while the server puts its files together. */
      val duringPull: () -> Unit = {},
      /** What happens once the first of them are on their way. */
      val duringArrival: () -> Unit = {},
      /** The message type that ends the server, or that it leaves without an answer. */
      val diesOn: String? = null,
      val ignores: String? = null,
      val capability: String? = "body-only",
      val protocolVersion: Int = CompanionWire.PROTOCOL_VERSION,
      val neverReady: Boolean = false,
      val answersHello: Boolean = true,
      val skipped: List<String> = emptyList(),
      /** The plugins that have changed data which nobody keeps. */
      val lost: List<String> = emptyList(),
      val lostFiles: List<String> = emptyList(),
      val hidesGamePort: Boolean = false,
      val hidesCompanionPort: Boolean = false,
      /** The plugins that the developer's builds on. Each has a file of its own once it runs. */
      val dependencies: List<String> = emptyList(),
      /** The one of them that [loadProblem] is about. Its files are not given back. */
      val failedDependency: String? = null,
      /** Whom the server has and does not run. */
      val notRunning: List<NotRunning> = emptyList(),
      /** The ports that it listens on for nobody but itself. */
      val loopbackPorts: List<Int> = emptyList(),
      val freeMemoryMib: Int? = null,
      /** The other plugins that have data which nobody keeps. */
      val unkept: List<String> = emptyList(),
      /** What the server has logged before its snapshot was taken. */
      val logged: List<String> = emptyList(),
  )

  /** Whether the plugin and its state were in the snapshot: nothing is pushed to such a server. */
  @Volatile private var isNative = false
  private val files = TreeMap<String, String>()
  private val gson = Gson()
  private val sharedRoots = mutableSetOf<String>()
  private var incoming = ByteArrayOutputStream()

  /** The `installPlugins` whose bundle is on its way, if it is not that of a push. */
  private var installing: JsonObject? = null

  /** What an installation has wait here, beside [Behavior.dependencies]. */
  private val waiting = CopyOnWriteArrayList<String>()

  /** The path in its bundle of everything that was installed. */
  val installed = CopyOnWriteArrayList<String>()

  /** The packages that the agent was told to record. */
  @Volatile var recorded: List<String>? = null

  private val socket =
      FakeCompanionSocket(
              token,
              behavior.protocolVersion,
              answerHello = behavior.answersHello,
              serverReadyOnWelcome = !behavior.neverReady,
              capability = behavior.capability,
              dependencies = behavior.dependencies,
              onMessage = ::answer,
          )
          .start()

  val port: Int? = socket.endpoint?.port?.takeUnless { behavior.hidesCompanionPort }

  /** What somebody does in the game, or the plugin with its files. */
  fun change(path: String, text: String) {
    synchronized(files) { files[path] = text }
  }

  fun contents(): Map<String, String> = synchronized(files) { TreeMap(files) }

  /** The companion reads the metadata again whenever somebody calls. */
  fun expect(token: String) {
    socket.token = token
  }

  fun dropConnection() = socket.dropConnection()

  override fun close() = socket.close()

  private fun answer(out: FakeCompanionSocket, line: String, payload: ByteArray) {
    val message = JsonParser.parseString(line).asJsonObject
    val type = message.get("type").asString
    if (type == Chunks.TYPE) return receive(out, message, payload)
    events += describe(type, message)
    when (type) {
      behavior.diesOn -> return close()
      behavior.ignores -> return
    }
    val id = message.get("requestId")?.asString.orEmpty()
    when (type) {
      "worldRefresh" -> {
        if (behavior.worldProblem == null && contents().none { it.key.startsWith("world/") }) {
          change("world/level.dat", "generated")
        }
        out.reply("worldReport", id, behavior.worldProblem)
      }
      "load" -> {
        isNative = message.get("jarPath").asString.isEmpty()
        recorded = message.getAsJsonArray("recordedPackages").map { it.asString }
        if (behavior.loadProblem == null) {
          for (plugin in behavior.dependencies + waiting + message.get("pluginName").asString) {
            synchronized(files) { files.putIfAbsent("plugins/$plugin/config.yml", "default") }
          }
        }
        out.reply("report", id, behavior.loadProblem) {
          behavior.failedDependency?.let { addProperty("failedDependency", it) }
          add("notRunning", gson.toJsonTree(behavior.notRunning))
          add("loopbackPorts", gson.toJsonTree(behavior.loopbackPorts))
          add("unkept", gson.toJsonTree(behavior.unkept))
          addProperty("freeMemoryMib", behavior.freeMemoryMib)
        }
      }
      "instantSwap" -> swap(out, message, id)
      "installPlugins" -> installing = message
      "pullDelta" -> give(out, gson.fromJson(message, PullDeltaRequest::class.java))
    }
  }

  private fun describe(type: String, message: JsonObject): String =
      when (type) {
        "status" -> "status ${message.get("state").asString}"
        "load" -> if (message.get("jarPath").asString.isEmpty()) "check" else "load"
        "installPlugins" -> {
          val now = message.getAsJsonArray("loadNow").map { it.asString }
          val later = message.getAsJsonArray("waiting").map { it.asJsonObject.get("name").asString }
          "install $now, waiting $later"
        }
        "pullDelta" -> if (message.get("running")?.asBoolean == true) "copy" else type
        "worldRefresh" -> if (message.has("generation")) "generate" else "refresh"
        else -> type
      }

  private fun FakeCompanionSocket.reply(
      type: String,
      id: String,
      problem: String?,
      more: JsonObject.() -> Unit = {},
  ) {
    val reply = JsonObject()
    reply.addProperty("type", type)
    reply.addProperty("requestId", id)
    reply.addProperty("status", if (problem == null) "ok" else "failed")
    problem?.let { reply.addProperty("message", it) }
    reply.more()
    send(reply.toString())
  }

  private fun swap(out: FakeCompanionSocket, message: JsonObject, id: String) {
    val classes = message.getAsJsonArray("classes").map { it.asJsonObject.get("name") }
    out.reply("instantReport", id, behavior.swapProblem) {
      behavior.swapProblem?.let { addProperty("reason", it) }
      addProperty("patched", classes.size)
      add("appliedClasses", gson.toJsonTree(classes))
    }
  }

  private fun receive(out: FakeCompanionSocket, chunk: JsonObject, payload: ByteArray) {
    incoming.write(payload)
    if (chunk.get("last")?.asBoolean != true) return
    val received = TreeMap<String, ByteArrayOutputStream>()
    val target =
        object : BundleReader.Target {
          override fun open(path: String): OutputStream =
              ByteArrayOutputStream().also { received[path] = it }

          override fun deleted(path: String) = error("a push deletes nothing")
        }
    BundleReader(incoming.toByteArray().inputStream()).read(target)
    incoming = ByteArrayOutputStream()
    installing?.let {
      installing = null
      return install(out, it, received.keys)
    }
    for ((path, content) in received) change(path, content.toString())
    sharedRoots += received.keys.map(SyncPaths::rootOf)
    if (behavior.ignores != "pushFiles") {
      out.reply("filesPushed", chunk.get("requestId").asString, behavior.pushProblem)
    }
  }

  private fun install(out: FakeCompanionSocket, message: JsonObject, paths: Set<String>) {
    installed += paths
    waiting += message.getAsJsonArray("waiting").map { it.asJsonObject.get("name").asString }
    if (behavior.ignores == "installPlugins") return
    out.reply("pluginsInstalled", message.get("requestId").asString, behavior.installProblem) {
      add("dependencies", gson.toJsonTree(behavior.dependencies + waiting))
    }
  }

  /**
   * As the real one: a root goes back if its files go on from the CLI's, and only then can one be
   * missing. [isNative] servers started with everything. The build is not given back.
   */
  private fun give(out: FakeCompanionSocket, request: PullDeltaRequest) {
    behavior.duringPull()
    val isShared = { path: String ->
      val root = SyncPaths.rootOf(path)
      isNative || root in sharedRoots || request.manifest.keys.none { SyncPaths.rootOf(it) == root }
    }
    val mine = contents().filterKeys { !it.startsWith("build/") && isShared(it) }
    val changed = mine.filter { (path, text) ->
      stampOf(text.byteInputStream()) != request.manifest[path]
    }
    val deleted = request.manifest.keys.filter { it !in mine && isShared(it) }
    out.reply("filesDelta", request.requestId, behavior.pullProblem) {
      addProperty("changed", changed.size)
      addProperty("deleted", deleted.size)
      add("skipped", gson.toJsonTree(behavior.skipped))
      add("lost", gson.toJsonTree(behavior.lost))
      add("lostFiles", gson.toJsonTree(behavior.lostFiles))
    }
    if (behavior.pullProblem != null) return
    behavior.duringArrival()
    val bytes = ByteArrayOutputStream()
    val bundle = BundleWriter(bytes)
    for ((path, text) in changed) bundle.file(path, text.byteInputStream())
    deleted.forEach(bundle::deleted)
    sharedRoots += mine.keys.map(SyncPaths::rootOf)
    bundle.finish()
    out.send(Chunks.encode(request.requestId, bytes.size(), last = true), bytes.toByteArray())
  }
}
