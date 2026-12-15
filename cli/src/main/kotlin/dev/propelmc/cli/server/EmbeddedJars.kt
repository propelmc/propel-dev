package dev.propelmc.cli.server

/** The companion and the agent, which travel inside the CLI. */
internal class EmbeddedJars(val companion: ByteArray, val agent: ByteArray) {
  companion object {
    /** Their names in the CLI's jar; `.bin`, because Shadow unpacks every `.jar` it finds. */
    private const val COMPANION = "/propel-dev-companion.bin"
    private const val AGENT = "/propel-dev-agent.bin"

    fun load() = EmbeddedJars(read(COMPANION), read(AGENT))

    private fun read(resource: String): ByteArray =
        checkNotNull(EmbeddedJars::class.java.getResourceAsStream(resource)) {
              "$resource is missing from this build of propel-dev"
            }
            .use { it.readBytes() }
  }
}
