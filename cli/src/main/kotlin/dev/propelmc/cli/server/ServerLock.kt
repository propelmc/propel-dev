package dev.propelmc.cli.server

/** The table of the server in a `propel.lock`, and those that belong to it. */
private val SERVER_TABLE = Regex("^\\[\\[?server[.\\]]")

/** A lock names the recipe that it is of, which nobody checks unless it is to be the very same. */
private const val NO_RECIPE =
    "recipe_hash = " + "\"sha256:0000000000000000000000000000000000000000000000000000000000000000\""

/**
 * What the project's [lock] says about the server alone, for one that has nothing else of the
 * project's. The rest pins nothing there, and would make it another request for every project. A
 * lock without a server stays as it is, for Propel to say what is wrong with it.
 */
internal fun lockOfServer(lock: String): String {
  val lines = lock.lines()
  val version = lines.takeWhile { !it.startsWith('[') }.filter { it.startsWith("version") }
  var isServer = false
  val server = lines.filter { line ->
    if (line.startsWith('[')) isServer = SERVER_TABLE.containsMatchIn(line)
    isServer && line.isNotBlank()
  }
  if (server.isEmpty()) return lock
  return (version + NO_RECIPE + server).joinToString("\n", postfix = "\n")
}
