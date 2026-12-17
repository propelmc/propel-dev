package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.ProgramResult
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.PropelTomlException
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

/** Ends the command with [message], and each of the [details] below it. */
internal fun TerminalUI.fail(message: String, details: List<String> = emptyList()): Nothing {
  block {
    error(message)
    details.forEach { status(it) }
  }
  throw ProgramResult(1)
}

/** The project's recipe, or null without one. Ends the command when it is of no use. */
internal fun TerminalUI.readRecipe(projectDir: File): PropelToml? =
    try {
      PropelTomlReader.readProject(projectDir)
    } catch (e: PropelTomlException) {
      fail(e.headline, e.problems)
    } catch (e: IOException) {
      fail("${PropelToml.FILE_NAME} cannot be read: $e")
    }
