package dev.propelmc.cli.session

import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.propel.LogLine

/**
 * The log of a server that has started with [plugin] in it, up to the offset [end], where its
 * snapshot was taken. Most of that is the server's own and the same each time, so only what may be
 * about the plugin goes to [show]. But if the plugin doesn't run, any of it may say why.
 *
 * So all of it waits until that is known, and behind it whatever the server says from then on.
 */
internal class StartLog(
    private val plugin: ProjectMetadata,
    private val end: Long,
    private val show: (String) -> Unit,
) {
  /** Null once they were shown, or if none are of the start. */
  private var waiting = if (end > 0) mutableListOf<LogLine>() else null
  private var isPluginRunning: Boolean? = null

  @Synchronized
  fun add(line: LogLine) {
    waiting?.add(line) ?: show(line.text)
    showOnceComplete()
  }

  @Synchronized
  fun pluginRuns(runs: Boolean) {
    isPluginRunning = runs
    showOnceComplete()
  }

  /** No more lines will come. */
  @Synchronized fun close() = showAll()

  /** [end] is always the end of a line, so the last one is there without any that follows it. */
  private fun showOnceComplete() {
    val isComplete = waiting?.lastOrNull()?.let { it.next >= end } ?: false
    if (isPluginRunning != null && isComplete) showAll()
  }

  private fun showAll() {
    val (start, later) = waiting.orEmpty().partition { it.next <= end }
    waiting = null
    val lines = start.map { it.text }
    (if (isPluginRunning == true) ofInterest(lines, plugin) else lines).forEach(show)
    later.forEach { show(it.text) }
  }
}

/**
 * What a server logs once it runs, which all goes to [show], but for one thing that it also says in
 * most starts: that it got to none of Mojang's addresses, with the trace below. It waits for them
 * for so long that it may be restored from its snapshot by then, and out of the [StartLog].
 */
internal class RunningLog(private val show: (String) -> Unit) : AutoCloseable {
  /** Only the line after it tells. Hardly anybody but Mojang's library has a line like it. */
  private var held: String? = null
  private var isInTrace = false

  @Synchronized
  fun add(line: String) {
    val before = held.also { held = null }
    if (before != null && line.startsWith(MOJANG)) {
      isInTrace = true
      return
    }
    before?.let(show)
    if (isInTrace && !LOG_STAMP.containsMatchIn(line)) return
    isInTrace = false
    if (line.replaceFirst(HEAD, "") == NO_CONNECTION) held = line else show(line)
  }

  @Synchronized
  override fun close() {
    held?.let(show)
    held = null
  }
}

/** `[12:00:00 INFO]: ` on Paper, `[12:00:00] [main/INFO]: ` on Fabric. */
private val HEAD = Regex("""^\[[\d:]+(?: |] \[[^]]*/)([A-Z]+)]:? """)

/** Java warns on stderr, in the middle of anything. Its next lines say who was the reason. */
private const val JAVA_WARNING = "WARNING: A "

private const val NO_CONNECTION = "Failed to connect"
private const val MOJANG = "com.mojang.authlib."

/**
 * What servers warn of at every start, as Propel runs them: offline, as root in a machine of their
 * own, and without the internet unless the recipe says otherwise. Each is how the message begins,
 * with the line after it where others may say the same.
 */
private val KNOWN =
    listOf(
        "$NO_CONNECTION\n$MOJANG",
        "Services are unavailable, unable to fetch uri",
        "Failed to request yggdrasil public key",
        "****************************",
        "YOU ARE RUNNING THIS SERVER AS AN ADMINISTRATIVE OR ROOT USER",
        "YOU ARE OPENING YOURSELF UP TO POTENTIAL RISKS",
        "FOR MORE INFORMATION, SEE https://madelinemiller.dev/",
        "**** SERVER IS RUNNING IN OFFLINE/INSECURE MODE!",
        "The server will make no attempt to authenticate usernames",
        "While this makes the game possible to play without internet access",
        "To change this, set \"online-mode\" to \"true\"",
        "[PaperVersionFetcher] Error while parsing version",
        "*** Error obtaining version information!",
        "[!] The timings profiler has been enabled",
        "${JAVA_WARNING}terminally deprecated method in",
        "${JAVA_WARNING}restricted method in",
    )

/**
 * The log [lines] of a server's start without the `INFO` ones that are not about [plugin], and
 * without what is [KNOWN]. In doubt a line stays: few errors of a plugin have its name in them.
 */
internal fun ofInterest(lines: List<String>, plugin: ProjectMetadata): List<String> {
  val first = lines.indexOfFirst(LOG_STAMP::containsMatchIn)
  if (first < 0) return lines // It looks like no log that is known here.
  val names =
      listOfNotNull(
          plugin.pluginName,
          plugin.jarPath.substringAfterLast('/'),
          plugin.logPrefix?.let { "[$it]" },
          // The logger of a class has its name.
          plugin.mainClass.substringBeforeLast('.', "").ifEmpty { null }?.let { "[$it." },
      )
  fun isOfInterest(entry: String): Boolean {
    val head = HEAD.find(entry)
    val message = entry.removePrefix(head?.value.orEmpty())
    val isKnown = head?.groupValues?.last() == "INFO" || KNOWN.any(message::startsWith)
    return !isKnown || names.any(entry::contains)
  }
  // Whatever comes before the first of them is Java's and the launcher's: no plugin is there yet.
  return entriesOf(lines.drop(first)).filter(::isOfInterest).flatMap { it.split('\n') }
}

/** Each line with what belongs to it, such as a stack trace. The first has a stamp. */
private fun entriesOf(lines: List<String>): List<String> {
  val entries = mutableListOf<MutableList<String>>()
  for (line in lines) {
    val isNew = LOG_STAMP.containsMatchIn(line) || line.startsWith(JAVA_WARNING)
    if (isNew) entries += mutableListOf(line) else entries.last() += line
  }
  return entries.map { it.joinToString("\n") }
}
