package dev.propelmc.cli.propel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FeaturesTest {

  private val firecracker =
      Features(
          listOf(
              "volumes",
              "blobs",
              "guest.renew_entropy",
              "instances.checkpoint",
              "instances.metadata",
              "plugins.resolve",
          )
      )

  @Test
  fun `a runtime with everything lacks nothing`() {
    assertEquals(emptyList<String>(), firecracker.missing)
    assertSame(firecracker, firecracker.requireAll())
    assertTrue(firecracker.takesCheckpoints)
    assertTrue(firecracker.resolvesPlugins)
    assertTrue("volumes" in firecracker)
  }

  @Test
  fun `one without checkpoints or plugins still serves a session`() {
    val gvisor = Features(listOf("blobs", "instances.metadata", "guest.renew_entropy"))
    gvisor.requireAll()
    assertFalse(gvisor.takesCheckpoints)
    assertFalse(gvisor.resolvesPlugins)
  }

  @Test
  fun `one from before features lacks every one that is required, in their order`() {
    val e = assertThrows(PropelTooOldException::class.java) { Features(emptyList()).requireAll() }
    assertEquals(Features.REQUIRED, e.missing)
    assertEquals(PropelTooOldException.MESSAGE, e.message)
    assertEquals(
        listOf("guest.renew_entropy"),
        Features(listOf("blobs", "instances.metadata")).missing,
    )
  }

  @Test
  fun `they read sorted, whatever order Propel sent them in`() {
    assertEquals("[b, c, d]", Features(listOf("d", "b", "c", "b")).toString())
  }

  @Test
  fun `a health answer without the field has none`() {
    assertEquals(emptySet<String>(), Health().features().names)
    assertEquals(setOf("blobs"), Health(features = listOf("blobs")).features().names)
    assertEquals(setOf("blobs"), ConnectInfo(features = listOf("blobs")).features().names)
    assertEquals(emptySet<String>(), ConnectInfo().features().names)
  }
}
