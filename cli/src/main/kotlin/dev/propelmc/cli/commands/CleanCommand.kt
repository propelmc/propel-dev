package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.gradle.GradleBridge
import dev.propelmc.cli.session.DevState
import dev.propelmc.cli.session.Key
import dev.propelmc.cli.session.SessionLock
import dev.propelmc.cli.session.SessionRecord
import dev.propelmc.cli.ui.InteractivePrompts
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
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
) : CliktCommand(name = "clean") {
  private val force by option("--force", "-f", help = "Do not ask for confirmation").flag()
  private val all by
      option("--all", "-a", help = "Delete all local state: operators, EULA and logs too").flag()
  private val projectDir = File(System.getProperty("user.dir"))
  private val stateDir = File(projectDir, STATE_DIR)

  override fun help(context: Context) = "Delete the dev world"

  override fun run() {
    try {
      clean()
    } finally {
      ui.endView()
    }
  }

  /** Never held while the user thinks: to others it would look as if a session ran. */
  private fun withoutSession(work: () -> Unit) {
    if (!stateDir.isDirectory) return work()
    val lock =
        try {
          SessionLock.take(projectDir)
        } catch (e: IOException) {
          ui.block { error("Cannot write to $STATE_DIR: ${e.message}") }
          throw ProgramResult(1)
        }
    if (lock == null) {
      ui.block {
        error("A 'propel dev' is running in this project")
        status("Stop it first, or press ${Key.RESET_WORLD.howTo} there to start the world over")
      }
      throw ProgramResult(1)
    }
    lock.use { work() }
  }

  private fun clean() {
    withoutSession {} // Before the user is asked about what cannot be done.
    // The lock stays: whoever waits for it would have another file than whoever comes after. The
    // record is none of the user's, and a session that was killed may have left it. Neither are
    // those that each build makes again.
    val unnamed = if (all) SESSION_FILES else SESSION_FILES + GradleBridge.FILES
    val present = stateDir.listFiles().orEmpty().filter { it.name !in unnamed }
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
    if (!force && !prompts.confirm("Are you sure?")) {
      ui.status("Cancelled")
      return
    }

    withoutSession {
      ui.block {
        doomed.forEach { delete(it) }
        blank()
        success("Clean. The next 'propel dev' starts with a fresh world")
      }
    }
  }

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
      error("Could not delete $label: ${e.message}")
      throw ProgramResult(1)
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

    /** A mode's dev world and the digest of its seed. The native mode has a directory for its. */
    private val WORLD_STATE = setOf(DevWorldStore.DIRECTORY, SeedWorldTracker.DIGEST_FILE)
  }
}
