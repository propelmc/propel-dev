package dev.propelmc.cli.world

import com.google.gson.Gson
import dev.propelmc.cli.sync.BundleWriter
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir

/** A state directory, and what the tests of the store do with it. */
abstract class DevWorldStoreTestBase {

  @TempDir lateinit var state: Path
  internal val scope = SyncScope("dev", "Shop")
  internal val windows = System.getProperty("os.name").startsWith("Windows")

  internal fun store() = DevWorldStore(state)

  internal fun write(path: String, text: String) {
    val file = state.resolve(path)
    Files.createDirectories(file.parent)
    Files.writeString(file, text)
  }

  /** Every file of the state directory, with its content. */
  internal fun tree(): Map<String, String> =
      Files.walk(state).use { paths ->
        paths
            .filter(Files::isRegularFile)
            .toList()
            .associate { state.relativize(it).joinToString("/") to Files.readString(it) }
            .toSortedMap()
      }

  internal fun bundle(files: Map<String, String>, deleted: List<String> = emptyList()): ByteArray {
    val out = ByteArrayOutputStream()
    val writer = BundleWriter(out)
    files.forEach { (path, text) -> writer.file(path, text.byteInputStream()) }
    deleted.forEach(writer::deleted)
    writer.finish()
    return out.toByteArray()
  }

  internal fun apply(files: Map<String, String>, deleted: List<String> = emptyList()) =
      store().apply(scope, bundle(files, deleted).inputStream())

  internal fun marker(deleted: List<String>, from: String = "LEGACY", to: String = from) =
      Gson()
          .toJson(
              mapOf(
                  "world" to "dev",
                  "plugin" to "Shop",
                  "deleted" to deleted,
                  "from" to from,
                  "to" to to,
              )
          )
}
