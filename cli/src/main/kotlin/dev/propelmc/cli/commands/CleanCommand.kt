package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.session.DevState
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionLog
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.session.SessionRequest
import dev.propelmc.cli.session.UnsavedServer
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.Platform
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SeedWorldTracker
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * `propel dev clean`: starts the dev world over. Never touches a committed file, nor anything while
 * a session runs, which would write its world back.
 */
internal class CleanCommand(
    ui: TerminalUI,
    private val prompts: InteractivePrompts,
    environment: PropelEnvironment,
) : PropelCommand("clean", ui, environment) {
  private val yes by option("-y", "--yes", help = "Don't ask").flag()
  private val all by
      option("--all", help = "The operators and the accepted EULA too, so all of .propel").flag()
  private val projectDir = File(System.getProperty("user.dir"))
  private val stateDir = File(projectDir, STATE_DIR)

  override fun help(context: Context) = "Delete the dev world and all else that its server has kept"

  /** Never held while the user thinks: to others it would look as if a session ran. */
  private fun withoutSession(work: () -> Unit) {
    if (!stateDir.isDirectory) return work()
    val lock =
        try {
          SessionLock.take(projectDir)
        } catch (e: IOException) {
          throw CommandFailed(INTERNAL, "Cannot write to $STATE_DIR: ${e.message}").because(e)
        }
    if (lock == null) {
      throw CommandFailed(
          PropelApiException.IN_USE,
          "A 'propel dev' is running in this project",
          listOf(
              "End it first with 'propel dev stop'. " +
                  "'propel dev reload --fresh-world' starts its world over"
          ),
      )
    }
    lock.use { work() }
  }

  override fun act() {
    withoutSession {} // Before the user is asked about what cannot be done.
    // The lock stays: whoever waits for it would have another file than whoever comes after. The
    // record is none of the user's, and a session that was killed may have left it. Neither are
    // those that each build or session makes again.
    val present = stateDir.list().orEmpty().filterNot(::isUnnamed).map { File(stateDir, it) }
    val (doomed, kept) =
        present
            .flatMap { if (all || it.name != DevState.NATIVE_DIR) listOf(it) else contentsOf(it) }
            .sortedBy(::label)
            .partition { all || it.name in WORLD_STATE }
    if (doomed.isEmpty()) {
      ui.block {
        status("Nothing to clean")
        keptLine(kept)
      }
      return
    }

    ui.block {
      status("This will delete:")
      for (entry in doomed) info(label(entry), Platform.formatSize(Platform.size(entry)))
      keptLine(kept)
    }
    if (!yes) confirm()

    withoutSession {
      ui.block {
        doomed.forEach { delete(it) }
        blank()
        success("Clean. The next 'propel dev' starts with a fresh world")
      }
    }
  }

  private fun confirm() {
    if (!prompts.isInteractive) {
      throw CommandFailed(
          PropelApiException.INVALID_ARGUMENT,
          "Nobody is here to say that this may go",
          listOf("Add --yes to delete it without a question"),
      )
    }
    if (!prompts.confirm("Are you sure?")) throw PromptCancelledException()
  }

  private fun isUnnamed(name: String): Boolean =
      name in SESSION_FILES ||
          SessionRequest.of(name) != null ||
          !all && (name in GradleBridge.FILES || SessionLog.isOne(name))

  private fun contentsOf(directory: File): List<File> = directory.listFiles().orEmpty().toList()

  private fun TerminalUI.keptLine(kept: List<File>) {
    if (kept.isEmpty()) return
    status("Kept: ${kept.joinToString { label(it) }}. Use --all to delete everything")
  }

  private fun TerminalUI.delete(entry: File) {
    val label = label(entry) // Once it is gone, nothing tells that it was a directory.
    try {
      deleteTree(entry.toPath())
    } catch (e: IOException) {
      throw CommandFailed(INTERNAL, "Could not delete $label: ${e.message}").because(e)
    }
    success("Deleted $label")
  }

  /** Removes a link itself, never what it points to: a world may be linked in from elsewhere. */
  private fun deleteTree(root: Path) {
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
          override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
          }

          override fun postVisitDirectory(dir: Path, failure: IOException?): FileVisitResult {
            failure?.let { throw it }
            Files.delete(dir)
            return FileVisitResult.CONTINUE
          }
        },
    )
  }

  private fun label(entry: File): String =
      entry.relativeTo(stateDir).invariantSeparatorsPath + if (entry.isDirectory) "/" else ""

  companion object {
    /** A project's local, uncommitted state. */
    const val STATE_DIR = ".propel"

    private val SESSION_FILES = setOf(SessionLock.FILE, SessionRecord.FILE)

    /**
     * A mode's dev world and the digest of its seed. The native mode has a directory for its. And
     * the server that has more of it, or the next session would bring it all back.
     */
    private val WORLD_STATE =
        setOf(DevWorldStore.DIRECTORY, SeedWorldTracker.DIGEST_FILE, UnsavedServer.FILE)
  }
}
