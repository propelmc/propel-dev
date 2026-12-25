package dev.propelmc.cli.testing

import dev.propelmc.cli.commands.SetupServices
import dev.propelmc.cli.commands.WarmUp
import dev.propelmc.cli.config.PropelTomlReader
import dev.propelmc.cli.config.SnapshotTuning
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.propel.PropelUnreachableException
import dev.propelmc.cli.server.DevCache
import dev.propelmc.cli.server.EmbeddedJars
import dev.propelmc.cli.ui.TerminalUI
import java.nio.file.Path

/** The agent is only sent, and nobody runs it. */
internal val testJars by lazy { EmbeddedJars(EmbeddedJars.load().companion, ByteArray(1)) }

/** A [WarmUp] on [propel], which by default nobody may reach, with a cache in [cacheDir]. */
internal fun testWarmUp(
    ui: TerminalUI,
    cacheDir: Path,
    environment: PropelEnvironment = PropelEnvironment({ null }),
    propel: (() -> PropelClient)? = null,
) =
    WarmUp(
        ui,
        { propel?.invoke() ?: throw PropelUnreachableException("Propel is not set up") },
        environment,
        { testJars },
        { DevCache(cacheDir) },
        { SnapshotTuning(vcpus = 2) },
    )

/** What PaperMC would say of any version. */
internal const val NEWEST_BUILD = 133L

/** [warmUp] with a PaperMC that nobody has to reach. */
internal fun testServices(warmUp: WarmUp, newestBuild: () -> Long = { NEWEST_BUILD }) =
    SetupServices(warmUp) { _, _ -> newestBuild() }

/** Whether this is the recipe of layer 0: a server that runs the companion and nothing else. */
internal fun isLayerZero(recipe: String) =
    "=-\"" in recipe && PropelTomlReader.read(recipe).plugins.size == 1
