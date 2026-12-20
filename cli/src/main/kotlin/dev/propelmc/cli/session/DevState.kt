package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RecipePaths
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SeedWorldTracker
import dev.propelmc.cli.world.SyncScope
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/**
 * What the project keeps from server to server in one mode: the world, its players, the data of the
 * plugin and of those that start with it, and the operators.
 *
 * The modes keep theirs apart, as they are not the same thing. In [ReloadMode.DYNAMIC] it is the
 * one world that the companion loads. In [ReloadMode.NATIVE] that world is the server's own level,
 * which Paper cannot unload, so nothing can be sent into a running server. There the whole level is
 * kept, with its other dimensions, and built into the next snapshot ([builtInto]).
 */
internal class DevState(
    private val projectDir: Path,
    private val mode: ReloadMode,
    val world: DevWorld,
    private val plugin: String,
) {
  private val directory: Path =
      projectDir.resolve(CleanCommand.STATE_DIR).let {
        if (mode == ReloadMode.NATIVE) it.resolve(NATIVE_DIR) else it
      }

  val store = DevWorldStore(directory, isWholeLevel = mode == ReloadMode.NATIVE)
  private val tracker = SeedWorldTracker(projectDir, store)

  /** Throws a [dev.propelmc.cli.world.WorldException] when the seed cannot be used. */
  fun requireSeed() = tracker.requireSeed(world)

  /**
   * What of this state goes into a server, and comes back from it. [dependencies] is what its
   * companion calls them.
   */
  fun scopeWith(dependencies: Collection<String>) = SyncScope(world.name, plugin, dependencies)

  /**
   * Throws the data of the plugins away that start with the project's: the [known] ones, or all
   * there is when no server has said yet which they are. Natively always all there is, as
   * [builtInto] has all of it in the next snapshot, also that of a plugin that started with the
   * project's once and no longer does.
   */
  fun forgetDependencies(known: Collection<String>?): Set<String> {
    val others = known.takeIf { mode == ReloadMode.DYNAMIC } ?: store.pluginsWithData()
    return store.forget(others - plugin)
  }

  fun prepare(): SeedWorldTracker.State = tracker.prepare(world)

  /** Throws the world, its players and all plugins' data away and starts again from the seed. */
  fun reset(): SeedWorldTracker.State = tracker.reset(world)

  /** Whether [other] is about the same world, from the same seed, in the same mode. */
  fun isSameWorldAs(other: DevState?): Boolean = other?.mode == mode && other.world == world

  /**
   * [recipe] with this state in it, for a server that starts with it. What the recipe itself copies
   * into the server wins over what the last server left there.
   */
  fun builtInto(recipe: PropelToml): PropelToml {
    if (mode != ReloadMode.NATIVE) return recipe
    val level = store.worldDir(world.name)
    val declared = recipe.files.map { RecipePaths.normalize(it.dest) }.toSet()
    val files =
        store
            .files(scopeWith(store.pluginsWithData()))
            .filterKeys { it == SyncPaths.OPS || it.startsWith("${SyncPaths.PLUGINS}/") }
            .filterKeys { it !in declared }
            .map { (path, file) -> FileCopy(relative(file), path) }
    return recipe.copy(
        world = if (store.hasWorld(world.name)) relative(level) else recipe.world,
        files = recipe.files + files,
    )
  }

  private fun relative(file: Path): String =
      projectDir.relativize(file).invariantSeparatorsPathString

  companion object {
    /** In [CleanCommand.STATE_DIR]. */
    const val NATIVE_DIR = "native"
  }
}
