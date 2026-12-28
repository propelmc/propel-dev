package dev.propelmc.cli.session

import dev.propelmc.cli.instant.InstantBanner
import dev.propelmc.cli.server.BaseSnapshot
import dev.propelmc.cli.ui.TerminalUI

/** Tells of a server that has just started what the last one was not like. */
internal class ServerNews(
    private val ui: TerminalUI,
    private val host: ServerHost,
    private val notices: PluginNotices,
) {
  private var announced: List<Pair<String, String>> = emptyList()
  private var onLoopback: List<Int> = emptyList()

  /** Whether the last server had next to no memory left. */
  private var wasShortOfMemory = false

  fun tell(fresh: DevServer, base: BaseSnapshot, plan: Plan, banner: InstantBanner) {
    announce(fresh, base, plan, banner)
    warnOfLoopback(fresh)
    warnOfMemory(fresh)
    notices.aboutKeepData(plan)
  }

  /** Where to play, on what, and how changes get there. */
  private fun announce(fresh: DevServer, base: BaseSnapshot, plan: Plan, banner: InstantBanner) {
    val mode = plan.selection.mode.name.lowercase()
    val extra = host.ports.extra
    val lines =
        listOf("Join:" to host.ports.addressOf(fresh).toString()) +
            extra.map { "Port ${it.number}:" to it.address.toString() } +
            listOf(
                SERVER to serverLine(plan, base.snapshot, host.tuning),
                "Plugin:" to "${plan.metadata.pluginName} ${plan.metadata.version}",
                "Mode:" to
                    mode +
                        (if (banner == InstantBanner.Armed) " + instant" else "") +
                        plan.selection.reason?.let { " ($it)" }.orEmpty(),
            ) +
            listOfNotNull(
                notices.startingWith(plan)?.let { "Start with it:" to it },
                notices.notKept(plan, fresh.report?.unkept.orEmpty())?.let {
                  "Data not kept:" to it
                },
            )
    if (lines == announced) return
    announced = lines
    ui.nextSection()
    for ((label, value) in lines) {
      // Its age alone is no news.
      val age = if (label == SERVER) ageLine(base.snapshot) else null
      ui.info(label, listOfNotNull(value, age).joinToString(" · "))
    }
    extra.mapNotNull { it.problem }.forEach(ui::warning)
    if (plan.hasCompanion && banner is InstantBanner.Unavailable) {
      ui.warning("Instant is not available: ${banner.reason}. Every change takes a full reload")
    }
    if (!plan.hasCompanion) ui.warning("The world starts over with every change in this mode")
  }

  /** Of the ports in `propel.toml` that no connection from here gets to. */
  private fun warnOfLoopback(fresh: DevServer) {
    val now =
        host.ports.extra.map { it.number }.filter(fresh.report?.loopbackPorts.orEmpty()::contains)
    for (port in now - onLoopback) {
      ui.warning(
          "Port $port answers only inside the server, as a plugin listens on 127.0.0.1 there"
      )
      ui.status("Have it listen on 0.0.0.0. The port is still for your own machine only")
    }
    onLoopback = now
  }

  /** Said again only once a server had enough. */
  private fun warnOfMemory(fresh: DevServer) {
    if (fresh.isShortOfMemory && !wasShortOfMemory) {
      ui.warning("The server has next to no memory left, which slows down all that runs on it")
      ui.status(MORE_MEMORY)
    }
    wasShortOfMemory = fresh.isShortOfMemory
  }

  companion object {
    private const val SERVER = "Server:"

    /** A small plugin leaves about 400 MiB. */
    const val LITTLE_MEMORY_MIB = 48
    const val MORE_MEMORY = "memory_mib under [vm] in propel.toml gives it more, such as 2048"
  }
}
