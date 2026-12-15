package dev.propelmc.cli.instant

import java.io.File
import java.util.zip.CRC32

/**
 * An immutable snapshot of one build's output: every `.class` file's bytes keyed by FQCN, a CRC per
 * resource file, the output directories the snapshot was read from and the libraries that go with
 * it. Captured after each successful compile; the [BaselineTracker] promotes a candidate to
 * baseline only once it is confirmed loaded in the live server.
 *
 * Holding full class bytes (not just hashes) is deliberate: the classifier needs old bytes for
 * structural comparison, and the patch payload needs new bytes for the wire — plugin outputs are
 * small enough that two full snapshots in memory are noise.
 *
 * [sourceDirs] is part of the snapshot's identity, not decoration. A mid-session build-config edit
 * (adding `kotlin("jvm")`, moving `sourceSets`) moves the output dirs, and the next capture then
 * reads a *different* tree: every class in it looks absent from the baseline, so the classifier
 * would report a change-set of phantom new classes the companion no-ops on and the CLI reports as
 * patched. Comparing the dirs turns that into an escalation.
 *
 * [libraries] are the runtime classpath, each entry by its path, size and time. The server has them
 * open, so a change to one (a new version, a sibling project built again) is never patched.
 */
internal class BuildCandidate(
    val classes: Map<String, ByteArray>,
    val resourceCrcs: Map<String, Long>,
    val sourceDirs: List<String> = emptyList(),
    val libraries: List<String> = emptyList(),
) {
  fun classCrc(fqcn: String): Long = classes[fqcn]?.let { crc32(it) } ?: 0L

  /** Whether nothing was written between this capture and [other]. */
  fun isSameBuildAs(other: BuildCandidate): Boolean =
      sourceDirs == other.sourceDirs &&
          libraries == other.libraries &&
          resourceCrcs == other.resourceCrcs &&
          classes.keys == other.classes.keys &&
          classes.all { (fqcn, bytes) -> bytes.contentEquals(other.classes[fqcn]) }

  companion object {
    /**
     * Reads the build output from disk. [classesDirs] are walked for `.class` files (FQCN from the
     * relative path); [resourcesDir] (may not exist) is walked for everything else. [libraries] are
     * jars and class directories. With a [cache], files provably unchanged since the previous
     * capture are reused instead of re-read — see [CaptureCache] for why that can't go stale.
     */
    fun capture(
        classesDirs: List<File>,
        resourcesDir: File?,
        cache: CaptureCache? = null,
        libraries: List<File> = emptyList(),
    ): BuildCandidate {
      val seen = mutableSetOf<String>()
      val classes = mutableMapOf<String, ByteArray>()
      for (dir in classesDirs) {
        if (!dir.exists()) continue
        dir.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .forEach { file ->
              val fqcn =
                  file.relativeTo(dir).path.removeSuffix(".class").replace(File.separatorChar, '.')
              seen += file.absolutePath
              classes[fqcn] = cache?.read(file) ?: file.readBytes()
            }
      }
      val resources = mutableMapOf<String, Long>()
      if (resourcesDir != null && resourcesDir.exists()) {
        resourcesDir
            .walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
              seen += file.absolutePath
              resources[file.relativeTo(resourcesDir).path.replace(File.separatorChar, '/')] =
                  cache?.crc32(file) ?: crc32(file.readBytes())
            }
      }
      cache?.retainOnly(seen)
      return BuildCandidate(
          classes,
          resources,
          sourceDirs(classesDirs, resourcesDir),
          libraries.flatMap(::stampsOf),
      )
    }

    /** Not by content: a library is replaced as a whole, and some are large. */
    private fun stampsOf(library: File): List<String> =
        library
            .walkTopDown()
            .filter { it.isFile }
            .map { "${it.absolutePath} ${it.length()} ${it.lastModified()}" }
            .sorted()
            .toList()

    /**
     * The capture's input tree, normalized so an equal list really does mean "same directories":
     * absolute paths, sorted (a metadata refresh may reorder the classes dirs without any of them
     * moving), resources dir tagged so it can't collide with a classes dir.
     */
    private fun sourceDirs(classesDirs: List<File>, resourcesDir: File?): List<String> =
        (classesDirs.map { "classes:${it.absolutePath}" } +
                listOfNotNull(resourcesDir?.let { "resources:${it.absolutePath}" }))
            .sorted()

    fun crc32(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value
  }
}
