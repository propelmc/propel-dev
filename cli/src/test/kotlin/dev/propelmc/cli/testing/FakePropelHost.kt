package dev.propelmc.cli.testing

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.json
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.ndjson
import dev.propelmc.cli.testing.FakePropelDaemon.Companion.raw
import dev.propelmc.cli.testing.FakePropelDaemon.Reply
import dev.propelmc.cli.testing.FakePropelDaemon.Request
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

  /** The digests of the local files that came with each, as JSON, or an empty one. */
  val inputs = CopyOnWriteArrayList<String>()

  /** The lock that came with each, or an empty one. */
  val locks = CopyOnWriteArrayList<String>()

  /** The snapshots that went from memory as nobody needs them any more. */
  val cooled = CopyOnWriteArrayList<String>()
  val servers = CopyOnWriteArrayList<Server>()
  val live: Server?
    get() = servers.lastOrNull { it.isUp }

  // What goes wrong next. Each stays until it is taken back.
  @Volatile var buildProblem: (recipe: String) -> Problem? = { null }
  @Volatile var spawnProblem: Problem? = null
  @Volatile var resetProblem: Problem? = null

  /**
   * Why the server does not start that a reset has made room for, whose old one is gone by then.
   */
  @Volatile var startProblem: Problem? = null

  /** What a reset says of the players that it could not hand over, as JSON. */
  @Volatile var cutOff: String? = null
  @Volatile var removeProblem: Problem? = null
  @Volatile var coolProblem: Problem? = null
  @Volatile var killProblem: Problem? = null
  @Volatile var resolveProblem: Problem? = null
  @Volatile var blobProblem: Problem? = null
  @Volatile var checkpointProblem: Problem? = null
  @Volatile var metadataProblem: Problem? = null

  /** Why no player can log in as a snapshot is built. */
  @Volatile var joinProblem: String? = null

  /** What Propel calls it: `failed`, or `failed_before` where it has not even tried. */
  @Volatile var joinReason = "failed"

  /** For how many servers there is room at once. */
  @Volatile var room = Int.MAX_VALUE

  /** Snapshots that are no use, and that Propel calls usable all the same. */
  val seemUsable = CopyOnWriteArrayList<String>()

  /** When it made its snapshots, and whether it says how far the log goes in them. */
  @Volatile var builtAt = "2026-12-25T10:00:00.123456789Z"
  @Volatile var tellsLogOffset = true

  /** Whether a server that is ended is still there when that is answered. */
  @Volatile var isSlowToKill = false

  /** How many of the next blobs are gone by the time that somebody asks for them. */
  @Volatile var missingBlobs = 0

  /** Another port of this machine that Propel passes on to the servers. */
  @Volatile var alsoForwards: Int? = null

  /** What the companions of the servers to come do. */
  @Volatile var behavior = FakeCompanion.Behavior()

  /** Holds builds back until it is opened, those that [isHeld] says. */
  @Volatile var buildGate = CountDownLatch(0)
  @Volatile var isHeld: (recipe: String) -> Boolean = { true }

  /** Holds back whether a snapshot is there. */
  @Volatile var lookGate = CountDownLatch(0)

  /** Holds back the answer that a server is there, which it is by then. */
  @Volatile var spawnAnswerGate = CountDownLatch(0)

  /** The same for the one that a reset makes. */
  @Volatile var resetAnswerGate = CountDownLatch(0)

  /** Holds back the answer to a checkpoint, whose successor is there by then. */
  @Volatile var checkpointAnswerGate = CountDownLatch(0)

  /** What a server logs for a console command. */
  @Volatile var console: (server: Server, line: String) -> List<String> = { _, _ -> emptyList() }

  /** The ids and names of servers that do not end when they are told to. */
  val immortal = CopyOnWriteArrayList<String>()

  /** What the recipes name by where it is published: each jar by the name it installs under. */
  val published = ConcurrentHashMap<String, Pair<String, ByteArray>>()

  /**
   * What it says it offers, every feature of a Firecracker runtime unless a test takes some away.
   * What it lacks it refuses as such a runtime would, but a session should never ask for it.
   */
  @Volatile var features = FIRECRACKER

  /** A gVisor runtime: no checkpoints. */
  fun likeGvisor() {
    features = FIRECRACKER - Features.CHECKPOINT
  }

  /** Every call, as `GET /v1/health`. */
  val calls: List<String>
    get() = daemon.requests.map { it.toString() }

  /**
   * Those that change something, but for the end of what an older version left behind, which every
   * session begins with.
   */
  val changes: List<String>
    get() =
        calls.filter { "POST" in it || "DELETE" in it }.filterNot(OF_OLDER_VERSION::containsMatchIn)

  fun forgetCalls() = daemon.requests.clear()

  /** What it was asked to start, the oldest first. */
  val spawnRequests: List<JsonObject>
    get() =
        daemon.requests
            .filter { "$it" == "POST /v1/instances" }
            .map { JsonParser.parseString(it.text).asJsonObject }

  /** An error of Propel's, as it words one. */
  class Problem(
      val code: String,
      val message: String,
      val details: String = "{}",
      val retryable: Boolean = false,
  ) {
    val json: String
      get() =
          """{"error":{"code":"$code","message":"$message","retryable":$retryable,"details":$details}}"""
  }

  inner class Server(
      val id: String,
      val name: String,
      val snapshot: String,
      metadata: JsonObject?,
      extraPorts: List<Int>,
      val gamePort: ServerSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()),
  ) {
    @Volatile
    var metadata: JsonObject? = metadata
      private set

    val token: String?
      get() = metadata?.get("dev_token")?.asString

    val companion: FakeCompanion? = token?.let { FakeCompanion(it, events, behavior) }

    /** Where Propel forwards the `network.ports` of its recipe, by their numbers on the server. */
    val extraPorts = extraPorts.associateWith {
      ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    }
    private val log = CopyOnWriteArrayList(behavior.logged)

    /** Where its log goes on after the snapshot. */
    val restoredAt = behavior.logged.sumOf { it.length + 1 }

    fun tell(metadata: JsonObject) {
      this.metadata = metadata
      token?.let { companion?.expect(it) }
    }

    @Volatile
    var isUp = true
      private set

    fun log(line: String) {
      log += line
    }

    /** Logs [lines] at once, and says at which offset they are. */
    fun log(lines: List<String>): Int =
        synchronized(log) { log.sumOf { it.length + 1 }.also { log += lines } }

    /**
     * The line at [index]. If that is yet to come, the answer waits for it, or for the end of the
     * server, as long as it is to [follow].
     */
    fun line(index: Int, follow: Boolean): String? {
      while (follow && index >= log.size && isUp) Thread.sleep(LOG_POLL_MS)
      return log.getOrNull(index)
    }

    /**
     * Ends as a server does that was killed, or that crashed. Its game port goes on if there is
     * [another] to have it.
     */
    fun end(another: Boolean = false) {
      isUp = false
      companion?.close()
      if (!another) gamePort.close()
      extraPorts.values.forEach { it.close() }
    }
  }

  private val snapshots = mutableMapOf<String, String>()

  /** The newest snapshot of each name. Only a checkpoint has one here. */
  private val namesOfSnapshots = mutableMapOf<String, String>()

  /** What there is to say of the snapshots that no player could log in for. */
  private val unvisited = ConcurrentHashMap<String, String>()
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
    lookGate.countDown()
    spawnAnswerGate.countDown()
    resetAnswerGate.countDown()
    checkpointAnswerGate.countDown()
    servers.forEach { it.end() }
    daemon.close()
  }

  // ── The API ─────────────────────────────────────────────────────────

  private fun answer(request: Request): Reply {
    val path = request.path.substringBefore('?').removePrefix("/v1/")
    val id = path.substringAfter("/").substringBefore("/")
    return when (path.substringBefore("/")) {
      "health" -> json(health())
      "blobs" -> if (request.method == "HEAD") raw(ByteArray(0)) else blob(id)
      "plugins" ->
          if (Features.PLUGINS_RESOLVE in features) resolve(body(request)) else notFound(id)
      "snapshots" ->
          when (request.method) {
            "POST" -> if (path.endsWith("/cool")) cool(id) else build(body(request))
            "DELETE" -> removeSnapshot(id)
            else -> look(id)
          }
      else -> aboutInstance(path, id, request)
    }
  }

  private fun aboutInstance(path: String, id: String, request: Request): Reply =
      when {
        path == "instances" -> spawn(body(request))
        path.endsWith("/reset") -> reset(id, body(request))
        path.endsWith("/checkpoint") ->
            if (Features.CHECKPOINT in features) checkpoint(id, body(request))
            else json(Problem("env_unsupported", "checkpoints need firecracker").json, 501)
        path.endsWith("/metadata") -> tell(id, body(request))
        path.endsWith("/exec") -> exec(id, body(request))
        path.endsWith("/logs") -> logs(id, request.path)
        request.method == "DELETE" -> kill(id)
        else -> find(id)?.let { json(describe(it)) } ?: notFound(id)
      }

  private fun body(request: Request) = JsonParser.parseString(request.text).asJsonObject

  private fun health() =
      JsonObject()
          .apply {
            addProperty("status", "ok")
            addProperty("api", 1)
            addProperty("backend", if (Features.CHECKPOINT in features) "firecracker" else "gvisor")
            add("features", JsonArray().apply { features.forEach(::add) })
          }
          .toString()

  private fun find(id: String) = servers.lastOrNull { it.isUp && (it.id == id || it.name == id) }

  private fun problem(it: Problem) =
      json(it.json, if (it.code == "capacity_exhausted") UNAVAILABLE else CONFLICT)

  private fun notFound(id: String) =
      json(Problem("not_found", "instance \\\"$id\\\" not found").json, NOT_FOUND)

  private fun build(request: JsonObject): Reply {
    val recipe = request.get("recipe").asString
    recipes += recipe
    inputs += request.get("inputs")?.toString().orEmpty()
    locks += request.get("lock")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
    val input = recipe + request.get("inputs")
    return ndjson { write ->
      if (isHeld(recipe)) awaitGate(write)
      write(resultOf(recipe, input, isForced = request.get("force")?.asBoolean == true))
    }
  }

  /** As Propel, which notices by what it writes that nobody listens any more, and then gives up. */
  private fun awaitGate(write: (String) -> Unit) {
    try {
      while (!buildGate.await(KEEPALIVE_MS, TimeUnit.MILLISECONDS)) {
        write("""{"event":"progress","phase":"boot"}""" + "\n")
      }
    } catch (e: IOException) {
      events += "build cancelled"
      throw e
    }
  }

  private fun resultOf(recipe: String, input: String, isForced: Boolean): String {
    buildProblem(recipe)?.let {
      events += "build failed"
      return """{"event":"error",${it.json.drop(1)}""" + "\n"
    }
    val cached = !isForced && synchronized(snapshots) { input in snapshots.values }
    val id =
        synchronized(snapshots) {
          snapshots.entries.lastOrNull { cached && it.value == input }?.key
              ?: "snp_${snapshots.size + 1}".also { snapshots[it] = input }
        }
    if (!cached && "warmup_join = false" !in recipe) {
      // As Propel, which tries again when it is made to build.
      val reason = if (isForced) "failed" else joinReason
      joinProblem?.let { unvisited[id] = """{"reason":"$reason","detail":"$it"}""" }
    }
    events += if (cached) "found $id" else "built $id"
    return """{"event":"progress","phase":"boot","msg":"booting"}""" +
        "\n" +
        """{"event":"result","snapshot":{"id":"$id","cached":$cached${facts(id, input)}}}""" +
        "\n"
  }

  /** A Modrinth plugin is asked for by a string, and any other by an object with its `url`. */
  private fun resolve(request: JsonObject): Reply {
    resolveProblem?.let {
      return problem(it)
    }
    val plugins = JsonArray()
    for (wanted in request.getAsJsonArray("plugins")) {
      val name = if (wanted.isJsonObject) wanted.asJsonObject.get("url") else wanted
      val (filename, jar) =
          published[name.asString]
              ?: return json(
                  Problem("recipe_invalid", "there is no ${name.asString}").json,
                  UNPROCESSABLE,
              )
      plugins.add(
          JsonObject().apply {
            addProperty("filename", filename)
            addProperty("sha256", "sha256:${Blob.of(jar).sha256}")
            addProperty("bytes", jar.size)
          }
      )
    }
    return json("""{"plugins":$plugins}""")
  }

  private fun blob(digest: String): Reply {
    blobProblem?.let {
      return problem(it)
    }
    val jar =
        published.values
            .map { it.second }
            .find { "sha256:${Blob.of(it).sha256}" == digest }
            .takeIf { missingBlobs-- <= 0 }
    return jar?.let { raw(it) } ?: json(Problem("not_found", "no such blob").json, NOT_FOUND)
  }

  /** As Propel, which also has one that is no use any more. */
  private fun look(idOrName: String): Reply {
    lookGate.await()
    val id = synchronized(snapshots) { namesOfSnapshots[idOrName] } ?: idOrName
    val input = synchronized(snapshots) { snapshots[id] } ?: return notFound(id)
    val eligible = input.isNotEmpty() || id in seemUsable
    return json("""{"id":"$id","eligible":$eligible${facts(id, input)}}""")
  }

  /** What the snapshot [id] says of itself: its server came out as the recipe [input] has it. */
  private fun facts(id: String, input: String): String {
    fun said(key: Regex) = key.find(input)?.groupValues?.get(1)
    val (type, version) = (said(SERVER) ?: "paper@26.3").split('@')
    val build = if (type == "paper") 278 else null
    val offset = behavior.logged.sumOf { it.length + 1 }.takeIf { tellsLogOffset }
    return ""","created_at":"$builtAt"""" +
        ""","guest":{"server":{"type":"$type","version":"$version","build":$build}}""" +
        ""","fingerprint":{"memory_mib":${said(MEMORY) ?: 2048},"vcpus":${said(VCPUS) ?: 4}}""" +
        ""","stats":{"snapshot_log_offset":$offset}""" +
        unvisited[id]?.let { ""","warmup_join":$it""" }.orEmpty()
  }

  /** Not among the [events], where it would be in the way of what happens to the servers. */
  private fun cool(id: String): Reply {
    coolProblem?.let {
      return problem(it)
    }
    val isUsed = servers.any { it.isUp && it.snapshot == id }
    if (!isUsed) cooled += id
    return json("""{"id":"$id","hot":"${if (isUsed) "stays" else "gone"}"}""")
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
    val snapshot = request.get("snapshot").asString
    val name = request.get("name").asString
    if (request.has("owner") && Features.OWNER !in features) {
      return problem(Problem("invalid_argument", "unknown field `owner`"))
    }
    val isFull = servers.count { it.isUp && it.name != name } >= room
    val full = Problem("capacity_exhausted", "no memory").takeIf { isFull }
    (spawnProblem?.let(::problem) ?: expired(snapshot) ?: full?.let(::problem))?.let {
      return it
    }
    find(name)?.let { holder ->
      if (request.get("replace")?.asBoolean != true) {
        return problem(Problem("name_conflict", "instance name \\\"$name\\\" is already in use"))
      }
      events += "replace"
      holder.end()
    }
    val metadata = request.get("metadata")?.takeIf { it.isJsonObject }?.asJsonObject
    val server = start(name, snapshot, metadata)
    events += "spawn $snapshot" // Whoever waits for it finds the server there.
    spawnAnswerGate.await()
    return json(describe(server))
  }

  private fun start(name: String, snapshot: String, metadata: JsonObject?) =
      Server(nextId(), name, snapshot, metadata, portsOf(snapshot)).also { servers += it }

  private fun nextId() = "ins_${servers.size + 1}"

  private fun portsOf(snapshot: String): List<Int> =
      PORTS.find(synchronized(snapshots) { snapshots[snapshot] }.orEmpty())
          ?.let { list -> list.groupValues[1].split(',').map { it.trim().toInt() } }
          .orEmpty() - COMPANION

  /** With a `snapshot`, the [events] have it. */
  private fun reset(id: String, request: JsonObject): Reply {
    val another = request.get("snapshot")?.asString
    val unknown =
        Problem("invalid_argument", "unknown field `snapshot`").takeIf {
          another != null && Features.RESET_SNAPSHOT !in features
        }
    (unknown ?: resetProblem)?.let {
      return problem(it)
    }
    val old = find(id) ?: return notFound(id)
    val snapshot = another ?: old.snapshot
    expired(snapshot)?.let {
      return it
    }
    old.end(another = true)
    val next = Server(nextId(), old.name, snapshot, old.metadata, portsOf(snapshot), old.gamePort)
    servers += next
    events += listOfNotNull("reset", another).joinToString(" ") // The server is there by now.
    if (startProblem != null) next.end()
    val fresh = JsonParser.parseString(describe(next))
    resetAnswerGate.await()
    cutOff?.let { fresh.asJsonObject.add("cut_off", JsonParser.parseString(it)) }
    return startProblem?.let(::problem) ?: json(fresh.toString())
  }

  /** The server goes on under another id, with its name and its metadata. */
  private fun checkpoint(id: String, request: JsonObject): Reply {
    checkpointProblem?.let {
      return problem(it)
    }
    val old = find(id) ?: return notFound(id)
    val name = request.get("name").asString
    val snapshot =
        synchronized(snapshots) {
          "snp_${snapshots.size + 1}"
              .also {
                val made = snapshots[old.snapshot].orEmpty()
                val kept = listOf(SERVER, MEMORY, VCPUS).mapNotNull { key -> key.find(made)?.value }
                snapshots[it] =
                    "checkpoint $name\n${kept.joinToString("\n")}\n" +
                        "ports = ${portsOf(old.snapshot) + COMPANION}"
                namesOfSnapshots[name] = it
              }
        }
    unvisited[old.snapshot]?.let { unvisited[snapshot] = it }
    old.end()
    val successor = describe(start(old.name, snapshot, old.metadata))
    events += "checkpoint $snapshot" // Whoever waits for it finds the successor there.
    checkpointAnswerGate.await()
    val made =
        """{"id":"$snapshot","name":"$name"${facts(snapshot, snapshots[snapshot].orEmpty())}}"""
    return json("""{"snapshot":$made,"instance":$successor}""", CREATED)
  }

  private fun tell(id: String, metadata: JsonObject): Reply {
    metadataProblem?.let {
      return problem(it)
    }
    val server = find(id) ?: return notFound(id)
    server.tell(metadata)
    events += "metadata"
    return json("""{"version":2}""")
  }

  /** Waits for what is expected as Propel does, until the server ends or the time is up. */
  private fun exec(id: String, request: JsonObject): Reply {
    val server = find(id) ?: return notFound(id)
    val line = request.get("line").asString
    events += "exec $line"
    val lines = console(server, line)
    val from = server.log(lines)
    val expect = request.get("expect")?.takeUnless { it.isJsonNull }?.asString
    val shown =
        if (expect == null) lines
        else
            lines
                .indexOfFirst { Regex(expect) in it }
                .takeIf { it >= 0 }
                ?.let { lines.take(it + 1) }
    if (shown != null) {
      val to = from + shown.sumOf { it.length + 1 }
      return json(
          """{"matched":${expect != null},"lines":${arrayOf(shown)},"offset_from":$from,"offset_to":$to}"""
      )
    }
    val deadline =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(request.get("timeout_ms").asLong)
    while (server.isUp && System.nanoTime() < deadline) Thread.sleep(LOG_POLL_MS)
    if (!server.isUp) {
      return json(Problem("internal", "guest closed the control channel").json, INTERNAL)
    }
    val problem = Problem("expect_not_matched", "no match", """{"lines":${arrayOf(lines)}}""")
    return json(problem.json, UNPROCESSABLE)
  }

  private fun arrayOf(lines: List<String>) = JsonArray().apply { lines.forEach(::add) }

  private fun kill(id: String): Reply {
    killProblem?.let {
      return problem(it)
    }
    if (id in immortal) return problem(Problem("internal", "it will not go"))
    find(id)?.let {
      events += "kill"
      if (!isSlowToKill) it.end()
    }
    return json("""{"id":"$id","state":"gone"}""")
  }

  private fun logs(id: String, path: String): Reply {
    val server = find(id) ?: return notFound(id)
    val from = path.substringAfter("from=", "").toIntOrNull() ?: server.restoredAt
    val follow = "follow=true" in path
    return ndjson { write ->
      var offset = 0
      for (index in generateSequence(0) { it + 1 }) {
        val line = server.line(index, follow) ?: break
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
    server.extraPorts.forEach { (guest, socket) -> forward(guest, socket.localPort) }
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

  companion object {
    private val OF_OLDER_VERSION = Regex("DELETE /v1/instances/dev-[0-9a-f]{12}(-next)?\\b(?!-)")
    /**
     * The features of a Firecracker runtime that matter here, by their names in its API document.
     */
    val FIRECRACKER =
        setOf(
            "blobs",
            "guest.renew_entropy",
            "instances.checkpoint",
            "instances.clock_offset",
            "instances.metadata",
            "instances.owner",
            "instances.reset_snapshot",
            "networks",
            "plugins.resolve",
            "snapshots.cool",
            "snapshots.remote",
            "volumes",
        )

    private const val LOG_POLL_MS = 10L
    private const val KEEPALIVE_MS = 10L
    /** As the session writes them into a recipe. */
    private val PORTS = Regex("""(?m)^ports = \[([^\]]+)]""")
    private val SERVER = Regex("""(?m)^type = "([^"#]+)""")
    private val MEMORY = Regex("""(?m)^memory_mib = (\d+)""")
    private val VCPUS = Regex("""(?m)^vcpus = (\d+)""")

    private const val GAME = 25_565
    private const val COMPANION = 7_173
    private const val EXTRA = 8_123
    private const val CREATED = 201
    private const val NOT_FOUND = 404
    private const val CONFLICT = 409
    private const val UNPROCESSABLE = 422
    private const val INTERNAL = 500
    private const val UNAVAILABLE = 503
  }
}
