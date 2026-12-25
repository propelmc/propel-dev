package dev.propelmc.cli.session

import dev.propelmc.cli.commands.CommandFailed
import dev.propelmc.cli.config.PropelTomlRules
import dev.propelmc.cli.config.RecipeSynthesizer
import dev.propelmc.cli.propel.HostAddress
import dev.propelmc.cli.propel.Instance
import dev.propelmc.cli.propel.PropelApiException
import java.io.IOException

/**
 * One of the `network.ports` in `propel.toml`, and where it is on this machine. [problem] says why
 * that is not at the same [number], if it is not.
 */
internal data class ExtraPort(
    val number: Int,
    val address: HostAddress,
    val problem: String? = null,
)

/**
 * Where the server is reached on this machine, over the length of a session. Propel forwards its
 * ports to numbers of its own choice, which may be others for the next server. So [game] is where
 * players join if somebody asked for that port (`--port`), and each of the `network.ports` has a
 * relay at its own number: the links that a plugin makes to its web server have that in them.
 *
 * The session goes on without a number that it cannot have, and tries again with the next server.
 */
internal class ServerPorts(private val game: PortRelay?) : AutoCloseable {
  @Volatile private var relays = emptyMap<Int, PortRelay>()

  /** Those of the server that these ports lead to, or last did. */
  var extra: List<ExtraPort> = emptyList()
    private set

  /** Where players join [server]. */
  fun addressOf(server: DevServer): HostAddress = game?.address ?: server.game

  /**
   * For a server that is about to be connected to. Where Propel runs in a virtual machine, its
   * ports are only passed on to this one, and nothing stopped a relay from taking one of them. It
   * would then connect to itself, so the extra ones make way, and for [game] this throws a
   * [CommandFailed].
   */
  fun check(instance: Instance) {
    val own = instance.ownPorts()
    keepRelays { it !in own }
    val port = game?.address?.port ?: return
    if (port !in own) return
    throw CommandFailed(
        PropelApiException.IN_USE,
        "Port $port is one that Propel uses itself",
        listOf("Choose another one with --port"),
    )
  }

  /**
   * Leads everything to [instance], which has its game port at [gameAddress]. [withCompanion]: the
   * session has a port of its own there, which is none of the plugin's.
   */
  fun leadTo(instance: Instance, gameAddress: HostAddress, withCompanion: Boolean) {
    game?.target = gameAddress
    val notExtra =
        setOfNotNull(
            PropelTomlRules.GAME_PORT,
            RecipeSynthesizer.COMPANION_PORT.takeIf { withCompanion },
        )
    val forwarded =
        instance.ports
            .filter { it.guest.toLong() !in notExtra }
            .mapNotNull { port -> port.address?.let { port.guest to it } }
            .toMap()
    val own = instance.ownPorts()
    keepRelays { it in forwarded && it !in own }
    extra = forwarded.map { (number, address) -> open(number, address, own) }
  }

  /** Closes the relays at all other numbers than those that are [wanted]. */
  private fun keepRelays(wanted: (Int) -> Boolean) {
    val (staying, leaving) = relays.entries.partition { wanted(it.key) }
    leaving.forEach { it.value.close() }
    relays = staying.associate { it.toPair() }
  }

  private fun open(number: Int, address: HostAddress, own: Set<Int>): ExtraPort {
    if (address.port == number) return ExtraPort(number, address)
    val why =
        when (number) {
          in own -> "is one that Propel uses itself"
          game?.address?.port -> "is where players join (--port)"
          else ->
              try {
                val relay = relays[number] ?: PortRelay(number).also { relays += number to it }
                relay.target = address
                return ExtraPort(number, relay.address)
              } catch (_: PortTakenException) {
                "is taken on this machine"
              } catch (e: IOException) {
                "cannot be used on this machine (${e.message})"
              }
        }
    return ExtraPort(number, address, "Port $number $why, so the server's is at $address")
  }

  /** Nobody gets in from here on, until there is another server. */
  fun leadNowhere() {
    game?.target = null
    relays.values.forEach { it.target = null }
  }

  override fun close() {
    game?.close()
    relays.values.forEach(PortRelay::close)
  }

  private companion object {
    fun Instance.ownPorts() = ports.mapNotNull { it.address?.port }.toSet()
  }
}
