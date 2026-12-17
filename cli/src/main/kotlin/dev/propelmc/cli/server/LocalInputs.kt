package dev.propelmc.cli.server

import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PluginJar
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipePaths
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.RequestBody
import dev.propelmc.cli.propel.UploadedFile
import dev.propelmc.cli.propel.UploadedInputs
import dev.propelmc.cli.world.WorldTar
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * What a recipe names by path, as the blobs Propel takes instead: the daemon may run in a VM or on
 * another machine, so it never reads the project itself. **Mirrors how Propel's own CLI collects
 * them** (`resolve/uploads.rs`): the same files, in the same order, confined to the project.
 */
internal class LocalInputs(
    private val projectDir: Path,
    /** Content for paths that are no files in the project, such as the companion's. */
    private val provided: Map<String, RequestBody> = emptyMap(),
) {
  /** [inputs] goes into the request, [blobs] has to be stored before it is sent. */
  class Collected(val inputs: UploadedInputs, val blobs: List<Named>)

  /** [name] says what the blob is, for whoever waits for its upload. */
  class Named(val name: String, val blob: Blob)

  fun collect(recipe: PropelToml): Collected {
    val blobs = mutableListOf<Named>()
    fun add(name: String, blob: Blob): String {
      if (blobs.none { it.blob.sha256 == blob.sha256 }) blobs += Named(name, blob)
      return blob.sha256
    }
    fun jars(sources: List<PluginSource>, what: String) =
        sources
            .withIndex()
            .filter { it.value is PluginSource.Path }
            .associate { (index, source) ->
              index to
                  jarsAt((source as PluginSource.Path).path, what).map { (name, blob) ->
                    UploadedFile(name, add(name, blob))
                  }
            }

    val inputs =
        UploadedInputs(
            plugins = jars(recipe.plugins, "plugins"),
            mods = jars(recipe.mods, "mods"),
            files =
                recipe.files.withIndex().associate { (index, file) ->
                  index to add(file.src, fileOf(file))
                },
            world = recipe.world?.let { add(it, worldAt(it)) },
            serverJar =
                (recipe.server.source as? ServerSource.Jar)?.let {
                  add(it.path, Blob.of(regularFile(it.path, "server.jar")))
                },
        )
    return Collected(inputs, blobs)
  }

  /** The jar at [path], or every jar in the directory [path], with the names they install under. */
  private fun jarsAt(path: String, what: String): List<Pair<String, Blob>> {
    provided[path]?.let {
      return listOf(path.substringAfterLast('/') to Blob.of(it))
    }
    val file = confined(path, what)
    if (!Files.isDirectory(file)) {
      if (!isJar(file)) throw LocalInputException("$what: \"$path\" is not a .jar file")
      return listOf(file.fileName.toString() to Blob.of(file))
    }
    val jars =
        Files.list(file).use { children ->
          children.toList().filter { isJar(it) && Files.isRegularFile(it) }
        }
    if (jars.isEmpty()) throw LocalInputException("$what: \"$path\" contains no .jar files")
    return jars.sortedWith(WorldTar.BY_NAME).map { jar ->
      requireInside(jar, jar.toString(), what)
      jar.fileName.toString() to Blob.of(jar)
    }
  }

  /** Where the jar of [plugin] is, wherever it is from. */
  fun pathOf(plugin: PluginJar): Path =
      when (val source = plugin.source) {
        is PluginSource.Path -> regularFile(source.path, "plugins")
        is PluginSource.Remote -> plugin.file
      }

  /** Where the source of [file] is, which is none of the [provided]. */
  fun pathOf(file: FileCopy): Path = regularFile(file.src, "files.src")

  fun jarOf(plugin: PluginJar): Blob = Blob.of(pathOf(plugin))

  fun fileOf(file: FileCopy): Blob =
      provided[file.src]?.let { Blob.of(it) } ?: Blob.of(pathOf(file))

  private fun worldAt(path: String): Blob = Blob.of(WorldTar(confined(path, "world.path")).body())

  private fun regularFile(path: String, what: String): Path {
    val file = confined(path, what)
    if (!Files.isRegularFile(file)) throw LocalInputException("$what: \"$path\" is not a file")
    return file
  }

  private fun confined(path: String, what: String): Path {
    if (!RecipePaths.isConfined(path)) {
      throw LocalInputException("$what: \"$path\" must be a path inside the project")
    }
    val file = projectDir.resolve(path)
    requireInside(file, path, what)
    return file
  }

  /** A link is fine as long as it stays in the project, as it is for Propel. */
  private fun requireInside(file: Path, shown: String, what: String) {
    val real =
        try {
          file.toRealPath()
        } catch (_: NoSuchFileException) {
          throw LocalInputException("$what: \"$shown\" does not exist")
        }
    if (!real.startsWith(projectDir.toRealPath())) {
      throw LocalInputException("$what: \"$shown\" leads out of the project; copy it in")
    }
  }

  /** As Propel takes a directory's jars: any case, not hidden. */
  private fun isJar(file: Path): Boolean {
    val name = file.fileName.toString()
    return !name.startsWith('.') && name.endsWith(".jar", ignoreCase = true)
  }
}

/** The recipe names a file that cannot be used. The message is meant for the user. */
internal class LocalInputException(message: String) : IOException(message)
