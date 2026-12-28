package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CleanCommand
import dev.propelmc.cli.config.DevWorld
import dev.propelmc.cli.config.FileCopy
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.ReloadMode
import dev.propelmc.cli.config.givesWayTo
import dev.propelmc.cli.config.mergedWith
import dev.propelmc.cli.config.path
import dev.propelmc.cli.server.LocalInputs
import dev.propelmc.cli.sync.SyncPaths
import dev.propelmc.cli.world.DevWorldStore
import dev.propelmc.cli.world.SeedWorldTracker
import dev.propelmc.cli.world.SyncScope
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/**
 * What the project keeps from server to server in one mode: the world, its players, the data of the
 * plugin and of those that start with it, the operators, and what else is new in the server's
 * directory.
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
   * [recipe] with this state in it, for a server that starts with it. Whose files win is told by
   * [mergedWith]. [without] leaves out what is to start over, as if it were gone already.
   */
  fun builtInto(recipe: PropelToml, without: StartOver = StartOver.NOTHING): PropelToml {
    if (mode != ReloadMode.NATIVE) return recipe
    val level = store.worldDir(world.name).takeIf { without < StartOver.EVERYTHING }
    val kept = keptFiles(emptyList(), without)
    // Whoever deletes one of these hears of it now, and not with the next reset.
    val inputs = LocalInputs(projectDir)
    recipe.files.filter { it.givesWayTo(kept) }.forEach { inputs.pathOf(it) }
    val files =
        recipe.files.mergedWith(kept.mapValues { (path, file) -> FileCopy(relative(file), path) }) {
          it
        }
    return recipe.copy(
        world = level?.takeIf { store.hasWorld(world.name) }?.let(::relative) ?: recipe.world,
        files = files.values.toList(),
    )
  }

  /**
   * Those of the recipe's [files] that a server does not get, as this state has its own of them,
   * each with where that is in the project. [dependencies] as in [scopeWith].
   */
  fun keptOver(files: List<FileCopy>, dependencies: Collection<String>): Map<FileCopy, String> {
    if (files.none { it.ifMissing == true }) return emptyMap()
    val kept = keptFiles(dependencies)
    return files.filter { it.givesWayTo(kept) }.associateWith { relative(kept.getValue(it.path)) }
  }

  /**
   * What of this state is a file of the server under the same path, so that the recipe may copy it
   * too: not the world, which has names of its own here. Natively it is the data of all plugins,
   * and what else is in the server's directory. A running server gets that only where its snapshot
   * has nothing, also from the recipe ([overruled]).
   */
  private fun keptFiles(
      dependencies: Collection<String>,
      without: StartOver = StartOver.NOTHING,
  ): Map<String, Path> {
    val isAll = mode == ReloadMode.NATIVE && without == StartOver.NOTHING
    val others = if (isAll) store.pluginsWithData() else dependencies
    val files = store.files(scopeWith(others))
    val kept = files.filterKeys {
      it == SyncPaths.OPS ||
          without < StartOver.EVERYTHING && it.startsWith("${SyncPaths.PLUGINS}/")
    }
    if (mode != ReloadMode.NATIVE || without == StartOver.EVERYTHING) return kept
    return kept +
        files
            .filterKeys { it.startsWith("${SyncPaths.SERVER}/") }
            .mapKeys { (path, _) -> path.removePrefix("${SyncPaths.SERVER}/") }
  }

  /**
   * What of this state a running server does not get, as the recipe's [files] have another one of
   * it. `whitelist.json` is one that every snapshot has, and that the companion takes all the same.
   */
  fun overruled(files: List<FileCopy>): Set<String> =
      files.filter { it.ifMissing != true }.map { "${SyncPaths.SERVER}/${it.path}" }.toSet()

  /** The names of the world and of the plugins that there is anything of. */
  fun whatIsThere(): Set<String> =
      store.pluginsWithData() + listOfNotNull(world.name.takeIf(store::hasWorld))

  private fun relative(file: Path): String =
      projectDir.relativize(file).invariantSeparatorsPathString

  companion object {
    /** In [CleanCommand.STATE_DIR]. */
    const val NATIVE_DIR = "native"
  }
}
