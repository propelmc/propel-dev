package dev.propelmc.cli.testing

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.ndjson
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.raw
import dev.propelmc.cli.testing.FakePropelDaemon.Reply
import dev.propelmc.cli.testing.FakePropelDaemon.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * A Propel that remembers: it builds snapshots, runs servers with a [FakeCompanion] in them and
 * takes them down, as far as a session can tell. How the real one words its answers is covered by
 * `PropelClientTest`, with captured ones.
 *
 * [events] has what happened to the servers and in them, in order and from all of them.
 */
internal class FakePropelHost : AutoCloseable {
  val events = CopyOnWriteArrayList<String>()

  /** The recipe of every build, also of one that only found its snapshot. */
  val recipes = CopyOnWriteArrayList<String>()
  val servers = CopyOnWriteArrayList<Server>()
  val live: Server?
    get() = servers.lastOrNull { it.isUp }

  // What goes wrong next. Each stays until it is taken back.
  @Volatile var buildProblem: (recipe: String) -> Problem? = { null }
  @Volatile var spawnProblem: Problem? = null
  @Volatile var resetProblem: Problem? = null
  @Volatile var removeProblem: Problem? = null
  @Volatile var killProblem: Problem? = null

  /** Another port of this machine that Propel passes on to the servers. */
  @Volatile var alsoForwards: Int? = null

  /** What the companions of the servers to come do. */
  @Volatile var behavior = FakeCompanion.Behavior()

  /** Holds builds back until it is opened. */
  @Volatile var buildGate = CountDownLatch(0)

  /** An error of Propel's, as it words one. */
  class Problem(val code: String, val message: String, val details: String = "{}") {
    val json: String
      get() =
          """{"error":{"code":"$code","message":"$message","retryable":false,"details":$details}}"""
  }

  inner class Server(
      val id: String,
      val name: String,
      val snapshot: String,
      metadata: JsonObject?,
  ) {
    val token: String? = metadata?.get("dev_token")?.asString
    val metadata: JsonObject? = metadata
    val companion: FakeCompanion? = token?.let { FakeCompanion(it, events, behavior) }
    val gamePort = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val log = CopyOnWriteArrayList<String>()

    @Volatile
    var isUp = true
      private set

    fun log(line: String) {
      log += line
    }

    /** The line at [index], which may be yet to come. Null once the server ended without it. */
    fun line(index: Int): String? {
      while (index >= log.size && isUp) Thread.sleep(LOG_POLL_MS)
      return log.getOrNull(index)
    }

    /** Ends as a server does that was killed, or that crashed. */
    fun end() {
      isUp = false
      companion?.close()
      gamePort.close()
    }
  }

  private val snapshots = mutableMapOf<String, String>()
  private val daemon = FakePropelDaemon.unix(::answer)

  fun client() = PropelClient(daemon.target, token = null)

  /** Makes a snapshot as useless as one is after its expiry or an update of Propel's. */
  fun expire(snapshot: String) = synchronized(snapshots) { snapshots[snapshot] = "" }

  private fun expired(snapshot: String): Reply? =
      Problem("snapshot_stale", "snapshot $snapshot was taken by another Propel")
          .takeIf { synchronized(snapshots) { snapshots[snapshot] }.isNullOrEmpty() }
          ?.let(::problem)

  /** Breaks every connection to Propel. The servers are still there. */
  fun dropConnections() = daemon.dropConnections()

  /** Ends the daemon, and its servers with it. */
  override fun close() {
    buildGate.countDown()
    servers.forEach { it.end() }
    daemon.close()
  }

  // ── The API ─────────────────────────────────────────────────────────

  private fun answer(request: Request): Reply {
    val path = request.path.substringBefore('?').removePrefix("/v1/")
    val id = path.substringAfter("/").substringBefore("/")
    return when {
      request.method == "HEAD" -> raw(ByteArray(0))
      path == "snapshots" -> build(body(request))
      path.startsWith("snapshots/") -> removeSnapshot(id)
      path == "instances" -> spawn(body(request))
      path.endsWith("/reset") -> reset(id)
      path.endsWith("/logs") -> logs(id, from = request.path.substringAfter("from=", "0").toInt())
      request.method == "DELETE" -> kill(id)
      else -> find(id)?.let { json(describe(it)) } ?: notFound(id)
    }
  }

  private fun body(request: Request) = JsonParser.parseString(request.text).asJsonObject

  private fun find(id: String) = servers.lastOrNull { it.isUp && (it.id == id || it.name == id) }

  private fun problem(it: Problem) =
      json(it.json, if (it.code == "capacity_exhausted") UNAVAILABLE else CONFLICT)

  private fun notFound(id: String) =
      json(Problem("not_found", "instance \\\"$id\\\" not found").json, NOT_FOUND)

  private fun build(request: JsonObject): Reply {
    val recipe = request.get("recipe").asString
    recipes += recipe
    buildGate.await()
    buildProblem(recipe)?.let {
      events += "build failed"
      return ndjson { write -> write("""{"event":"error",${it.json.drop(1)}""" + "\n") }
    }
    val input = recipe + request.get("inputs")
    val cached = synchronized(snapshots) { input in snapshots.values }
    val id =
        synchronized(snapshots) {
          snapshots.entries.firstOrNull { it.value == input }?.key
              ?: "snp_${snapshots.size + 1}".also { snapshots[it] = input }
        }
    events += if (cached) "found $id" else "built $id"
    return ndjson { write ->
      write("""{"event":"progress","phase":"boot","msg":"booting"}""" + "\n")
      write("""{"event":"result","snapshot":{"id":"$id","cached":$cached}}""" + "\n")
    }
  }

  private fun removeSnapshot(id: String): Reply {
    removeProblem?.let {
      return problem(it)
    }
    events += "removed $id"
    expire(id)
    return json("""{"id":"$id"}""")
  }

  private fun spawn(request: JsonObject): Reply {
    spawnProblem?.let {
      return problem(it)
    }
    val snapshot = request.get("snapshot").asString
    expired(snapshot)?.let {
      return it
    }
    val metadata = request.get("metadata")?.takeIf { it.isJsonObject }?.asJsonObject
    events += "spawn $snapshot"
    return json(describe(start(request.get("name").asString, snapshot, metadata)))
  }

  private fun start(name: String, snapshot: String, metadata: JsonObject?) =
      Server("ins_${servers.size + 1}", name, snapshot, metadata).also { servers += it }

  private fun reset(id: String): Reply {
    resetProblem?.let {
      return problem(it)
    }
    val old = find(id) ?: return notFound(id)
    expired(old.snapshot)?.let {
      return it
    }
    events += "reset"
    old.end()
    return json(describe(start(old.name, old.snapshot, old.metadata)))
  }

  private fun kill(id: String): Reply {
    killProblem?.let {
      return problem(it)
    }
    find(id)?.let {
      events += "kill"
      it.end()
    }
    return json("""{"id":"$id","state":"gone"}""")
  }

  private fun logs(id: String, from: Int): Reply {
    val server = find(id) ?: return notFound(id)
    return ndjson { write ->
      var offset = 0
      for (index in generateSequence(0) { it + 1 }) {
        val line = server.line(index) ?: break
        val next = offset + line.length + 1
        if (offset >= from) {
          val json = JsonObject()
          json.addProperty("offset", offset)
          json.addProperty("next", next)
          json.addProperty("text", line)
          write("$json\n")
        }
        offset = next
      }
    }
  }

  private fun describe(server: Server): String {
    val ports = JsonArray()
    fun forward(guest: Int, host: Int) =
        ports.add(
            JsonObject().apply {
              addProperty("guest", guest)
              addProperty("host", "127.0.0.1:$host")
            }
        )
    if (!behavior.hidesGamePort) forward(GAME, server.gamePort.localPort)
    server.companion?.port?.let { forward(COMPANION, it) }
    alsoForwards?.let { forward(EXTRA, it) }
    return JsonObject()
        .apply {
          addProperty("id", server.id)
          addProperty("name", server.name)
          addProperty("snapshot", server.snapshot)
          addProperty("state", "ready")
          add("ports", ports)
        }
        .toString()
  }

  private companion object {
    const val LOG_POLL_MS = 10L
    const val GAME = 25_565
    const val COMPANION = 7_173
    const val EXTRA = 8_123
    const val NOT_FOUND = 404
    const val CONFLICT = 409
    const val UNAVAILABLE = 503
  }
}
