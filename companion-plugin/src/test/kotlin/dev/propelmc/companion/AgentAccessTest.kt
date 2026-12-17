package dev.propelmc.companion

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * [AgentAccess] against the real agent, which it knows by the names of its methods only. The JVM of
 * the tests was not started with it, so there is nothing to patch with.
 */
class AgentAccessTest {
  private val agent = Class.forName("dev.propelmc.agent.PropelDevAgent")

  private fun prefixes(): List<String> {
    val field = agent.getDeclaredField("recordedPrefixes").apply { isAccessible = true }
    return (field.get(null) as Array<*>).map { it.toString() }
  }

  @AfterEach fun recordEverything() = AgentAccess.setRecordedPackages(emptyList())

  @Test
  fun `the agent hears which packages to record, and that it is all of them`() {
    AgentAccess.setRecordedPackages(listOf("com.acme.shop", "com.acme.lib"))
    assertEquals(listOf("com/acme/shop/", "com/acme/lib/"), prefixes())
    AgentAccess.setRecordedPackages(emptyList())
    assertEquals(emptyList<String>(), prefixes())
  }

  @Test
  fun `the other calls reach it, too`() {
    val loader = object : ClassLoader() {}
    assertNull(AgentAccess.instrumentation())
    assertEquals(AgentAccess.UNKNOWN_CRC, AgentAccess.loadedCrc(loader, "a.B"))
    assertFalse(AgentAccess.wasPatched(loader, "a.B"))
    AgentAccess.updateCrc(loader, "a.B", crc = 7)
    assertEquals(7, AgentAccess.loadedCrc(loader, "a.B"))
    assertEquals(true, AgentAccess.wasPatched(loader, "a.B"))
  }
}
