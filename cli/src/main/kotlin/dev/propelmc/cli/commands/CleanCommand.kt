package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.session.DevState
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import dev.propelmc.cli.util.Platform
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** `propel dev clean`: starts the dev world over. Never touches a committed file. */
internal class CleanCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
) : CliktCommand(name = "clean") {
  private val force by option("--force", "-f", help = "Do not ask for confirmation").flag()
  private val all by
      option("--all", "-a", help = "Delete all local state: operators, EULA and logs too").flag()
  private val stateDir = File(System.getProperty("user.dir"), STATE_DIR)

  override fun help(context: Context) = "Delete the dev world"

  override fun run() {
    try {
      clean()
    } finally {
      ui.endView()
    }
  }

  private fun clean() {
    val present = stateDir.listFiles().orEmpty().sortedBy { it.name }
    val (doomed, kept) = present.partition { all || it.name in WORLD_STATE }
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

    ui.block {
      doomed.forEach { delete(it) }
      blank()
      success("Clean. The next 'propel dev' starts with a fresh world")
    }
  }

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

  private fun label(entry: File): String = if (entry.isDirectory) "${entry.name}/" else entry.name

  companion object {
    /** A project's local, uncommitted state. */
    const val STATE_DIR = ".propel"

    /** The dev worlds of both modes, and the digest of the seed each started from. */
    private val WORLD_STATE = setOf("dev-world", "seed-world.sha256", DevState.NATIVE_DIR)
  }
}
