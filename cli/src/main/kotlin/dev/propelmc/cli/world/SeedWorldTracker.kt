package dev.propelmc.cli.world

import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.propel.Blob
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Starts a project's dev world from the world its recipe names, once. From then on the dev world is
 * the developer's, and a seed that changes is reported, never copied over it.
 *
 * `.propel/seed-world.sha256` remembers which seed each dev world came from, in the format of
 * `sha256sum`: a digest of the world's content and the dev world's name.
 */
internal class SeedWorldTracker(
    private val projectDir: Path,
    private val stateDir: Path = projectDir.resolve(CleanCommand.STATE_DIR),
) {
  enum class State {
    /** A new dev world was copied from the seed. */
    SEEDED,

    /** The recipe names no seed, and there is no dev world yet: the server generates one. */
    NEW,

    /** The dev world goes on from the last session, and its seed is still the same. */
    KEPT,

    /** As [KEPT], but the recipe has another seed now. */
    DRIFTED,
  }

  private val store = DevWorldStore(stateDir)
  private val digests = stateDir.resolve(DIGEST_FILE)

  /** Throws a [WorldException] when the seed of [world] cannot be used, and changes nothing. */
  fun requireSeed(world: DevWorld) {
    world.seedPath?.let(::seedDirectory)
  }

  /** Makes the dev world ready for a session, and says where it came from. */
  fun prepare(world: DevWorld): State {
    val seed = world.seedPath?.let { WorldTar(seedDirectory(it), IGNORED) }
    val digest = seed?.let { Blob.of(it.body()).sha256 }
    val recorded = readDigests()
    if (Files.isDirectory(store.worldDir(world.name))) {
      return if (recorded[world.name] == digest) State.KEPT else State.DRIFTED
    }
    if (digest == null) {
      writeDigests(recorded - world.name)
      return State.NEW
    }
    // Copied beside its place and moved there last, so that a copy cut short is never a dev world.
    val staged = store.scratch("seed")
    copyTree(seedDirectory(world.seedPath), staged)
    writeDigests(recorded + (world.name to digest))
    Files.move(staged, store.worldDir(world.name), ATOMIC_MOVE)
    return State.SEEDED
  }

  /**
   * Throws the dev world away, with its players and the plugin's data, and starts it again. Not
   * when there is no seed to start it from.
   */
  @OptIn(ExperimentalPathApi::class)
  fun reset(world: DevWorld): State {
    requireSeed(world)
    if (Files.exists(store.root)) {
      val trash = stateDir.resolve(".${DevWorldStore.DIRECTORY}-deleting-${System.nanoTime()}")
      Files.move(store.root, trash, ATOMIC_MOVE)
      trash.deleteRecursively()
    }
    Files.deleteIfExists(digests)
    return prepare(world)
  }

  private fun seedDirectory(path: String): Path {
    val directory = projectDir.resolve(path)
    if (!Files.isDirectory(directory)) {
      throw WorldException("world.path: \"$path\" is not a directory in the project")
    }
    if (!directory.toRealPath().startsWith(projectDir.toRealPath())) {
      throw WorldException("world.path: \"$path\" leads out of the project; copy the world in")
    }
    return directory
  }

  private fun copyTree(from: Path, to: Path) {
    Files.createDirectories(to)
    Files.list(from).use { children ->
      for (child in children) {
        if (child.fileName.toString() in IGNORED) continue
        val target = to.resolve(child.fileName.toString())
        if (Files.isDirectory(child)) copyTree(child, target) else Files.copy(child, target)
      }
    }
  }

  private fun readDigests(): Map<String, String> =
      if (!Files.isRegularFile(digests)) emptyMap()
      else
          Files.readAllLines(digests)
              .mapNotNull { DIGEST_LINE.matchEntire(it)?.destructured }
              .associate { (digest, name) -> name to digest }

  private fun writeDigests(byName: Map<String, String>) {
    if (byName.isEmpty()) {
      Files.deleteIfExists(digests)
      return
    }
    Files.createDirectories(stateDir)
    val temporary = stateDir.resolve("$DIGEST_FILE.tmp")
    Files.writeString(temporary, byName.entries.joinToString("") { "${it.value}  ${it.key}\n" })
    Files.move(temporary, digests, ATOMIC_MOVE, REPLACE_EXISTING)
  }

  companion object {
    const val DIGEST_FILE = "seed-world.sha256"

    /** What a server or a desktop leaves in a world that says nothing about it. */
    val IGNORED = setOf("session.lock", ".DS_Store")

    private val DIGEST_LINE = Regex("""([0-9a-f]{64}) {2}(.+)""")
  }
}
