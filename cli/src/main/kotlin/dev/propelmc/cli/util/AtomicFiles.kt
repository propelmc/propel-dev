package dev.propelmc.cli.util

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.deleteIfExists

/**
 * Has [write] make a whole file beside [target] and puts it in its place then, so that whoever
 * reads [target] at any time finds the one or the other. Nothing changes when [write] fails.
 */
internal fun replaceFile(target: Path, write: (Path) -> Unit) {
  Files.createDirectories(target.parent)
  val unfinished = Files.createTempFile(target.parent, "unfinished", ".tmp")
  try {
    write(unfinished)
    Files.move(unfinished, target, ATOMIC_MOVE, REPLACE_EXISTING)
  } finally {
    unfinished.deleteIfExists()
  }
}
