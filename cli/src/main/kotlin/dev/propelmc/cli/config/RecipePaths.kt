package dev.propelmc.cli.config

/** Paths in a recipe: `/`-separated on every host, as Propel reads them. */
internal object RecipePaths {

  /** Whether [path] stays inside the project: relative, and no `..`. */
  fun isConfined(path: String): Boolean =
      path.isNotBlank() && !isAbsolute(path) && path.split('/', '\\').none { it == ".." }

  /** Whether [path] is one of the whole machine, be it a Windows one. */
  fun isAbsolute(path: String): Boolean =
      path.startsWith('/') || path.startsWith('\\') || DRIVE.containsMatchIn(path)

  /**
   * [path] in the one form paths are compared in (`./a//b/` is `a/b`), or null when it is empty,
   * absolute, climbs out with `..` or has a `\`.
   */
  fun normalize(path: String): String? {
    if (path.startsWith('/') || '\\' in path) return null
    val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
    return parts.takeIf { it.isNotEmpty() && ".." !in it }?.joinToString("/")
  }

  private val DRIVE = Regex("^[A-Za-z]:")
}

/** Where it goes, in the one form paths are compared in. Only for a recipe that was checked. */
internal val FileCopy.path: String
  get() = checkNotNull(RecipePaths.normalize(dest)) { "\"$dest\" is no path in a server" }

/** Whether it is not copied, as the server has its own of it among what is [kept], by path. */
internal fun FileCopy.givesWayTo(kept: Map<String, *>): Boolean = ifMissing == true && path in kept

/**
 * The files of the recipe and those that are [kept] from the last server, by path. The recipe's
 * win, unless they give way ([givesWayTo]).
 */
internal fun <T> List<FileCopy>.mergedWith(
    kept: Map<String, T>,
    source: (FileCopy) -> T,
): Map<String, T> = kept + filterNot { it.givesWayTo(kept) }.associate { it.path to source(it) }

/** Whether the server gets it below [directory], which is in its normal form. */
internal fun FileCopy.isIn(directory: String): Boolean = path.startsWith("$directory/")
