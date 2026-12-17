package dev.propelmc.cli.config

/** Paths in a recipe: `/`-separated on every host, as Propel reads them. */
internal object RecipePaths {

  /** Whether [path] stays inside the project: relative, and no `..`. */
  fun isConfined(path: String): Boolean =
      path.isNotBlank() &&
          !path.startsWith('/') &&
          !path.startsWith('\\') &&
          !DRIVE.containsMatchIn(path) &&
          path.split('/', '\\').none { it == ".." }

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

/** Whether the server gets it below [directory], which is in its normal form. */
internal fun FileCopy.isIn(directory: String): Boolean =
    RecipePaths.normalize(dest).orEmpty().startsWith("$directory/")
