package dev.propelmc.companion.testing

import org.mockbukkit.mockbukkit.ServerMock

/** MockBukkit's server has no `commands.yml`. This one's aliases are [aliases]. */
internal open class AliasesServerMock(
    private val aliases: Map<String, Array<String>> = emptyMap()
) : ServerMock() {
  override fun getCommandAliases(): Map<String, Array<String>> = aliases
}
