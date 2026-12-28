package dev.propelmc.companion.sync

import java.io.File
import java.io.IOException

/**
 * The names under which the CLI and the companion exchange files. Mirror of the CLI's `SyncPaths`;
 * the modules share no code.
 *
 * A path is logical: each side keeps the dev world, the players and the plugins' data wherever its
 * own layout has them. It is `/`-separated and stays below its root on every system, so anything
 * that could lead elsewhere is refused before it becomes a [File].
 */
internal object SyncPaths {
  /** The dev world's directory. */
  const val WORLD = "world"

  /**
   * What makes the dev world a level of its own, with the nether, the end and the players. Only
   * from Minecraft 26 on: before that it is in the world's own directory.
   */
  const val LEVEL_DAT = "level.dat"

  /** The server's nether and end, which its portals lead to. Only once somebody has been there. */
  const val NETHER = "nether"
  const val THE_END = "the_end"

  /** `data`, `stats` and `advancements`: one file each per player. */
  const val PLAYERS = "players"

  /** `plugins/<name>`: what the plugin under development keeps, or one that starts with it. */
  const val PLUGINS = "plugins"

  const val OPS = "ops.json"

  /**
   * `server/<entry>`: what else there is in the server's directory that no server starts with, such
   * as the folder of a plugin that keeps its files outside of `plugins`.
   */
  const val SERVER = "server"

  /**
   * `dimensions/<namespace>/<key>`: the worlds that plugins have made. Only from Minecraft 26 on:
   * before that each is an entry of the server's directory.
   */
  const val DIMENSIONS = "dimensions"

  /** The plugin's own build; only ever sent to the server. */
  const val BUILD = "build"

  /** With the namespace. */
  private const val PARTS_OF_A_DIMENSION = 3

  /** Of those that have more than one root below them, how many parts the path of each has. */
  private val LENGTH_OF_ROOT = mapOf(PLUGINS to 2, SERVER to 2, DIMENSIONS to PARTS_OF_A_DIMENSION)

  private const val MAX_LENGTH = 4_096
  private val FORBIDDEN = charArrayOf('\\', ':', '\u0000')

  /** Whether [path] is relative, has no `.`, `..` or empty part, and means the same anywhere. */
  fun isSafe(path: String): Boolean =
      path.length in 1..MAX_LENGTH &&
          path.none { it in FORBIDDEN } &&
          path.split('/').none { it.isEmpty() || it == "." || it == ".." }

  /** Whether [name] can be the name of one directory, as a plugin's has to be for its data. */
  fun isName(name: String): Boolean = isSafe(name) && '/' !in name

  /**
   * What [path] goes or stays with as a whole: its first part, or of a plugin's data, a world of a
   * plugin and the like the directory. One may be there while another is not.
   */
  fun rootOf(path: String): String {
    val first = path.substringBefore('/')
    val length = LENGTH_OF_ROOT[first] ?: return first
    return path.split('/').take(length).joinToString("/")
  }

  /** [path], or an [UnsafePathException]. */
  fun requireSafe(path: String): String =
      if (isSafe(path)) path else throw UnsafePathException(path)

  /**
   * The file [path] names below [root]. Refuses one that would be reached through a link: whoever
   * made it, writing there would leave [root].
   */
  fun resolve(root: File, path: String): File {
    var file = root
    for (part in requireSafe(path).split('/')) {
      file = File(file, part)
      if (java.nio.file.Files.isSymbolicLink(file.toPath())) throw UnsafePathException(path)
    }
    return file
  }
}

internal class UnsafePathException(path: String) :
    IOException("refused the path \"${path.take(MAX_SHOWN).filterNot(Char::isISOControl)}\"") {
  private companion object {
    const val MAX_SHOWN = 200
  }
}
