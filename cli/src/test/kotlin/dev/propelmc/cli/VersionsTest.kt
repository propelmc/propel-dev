package dev.propelmc.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VersionsTest {

  @Test
  fun `calendar versions have their own API coordinates and need Java 25`() {
    assertEquals("26.3.build.+", Versions.paperApi("26.3"))
    assertEquals(25, Versions.java("26.1.2"))
    assertEquals(
        "org.mockbukkit.mockbukkit:mockbukkit-v26.3:4.134.1",
        Versions.mockbukkit("26.3"),
    )
  }

  @Test
  fun `versions before them are snapshots on Java 21`() {
    assertEquals("1.21.11-R0.1-SNAPSHOT", Versions.paperApi("1.21.11"))
    assertEquals(21, Versions.java("1.21.11"))
    assertEquals(
        "org.mockbukkit.mockbukkit:mockbukkit-v1.21:4.108.0",
        Versions.mockbukkit("1.21.11"),
    )
  }

  @Test
  fun `a version without a MockBukkit release has no coordinates`() {
    assertNull(Versions.mockbukkit("1.19.4"))
    assertNull(Versions.mockbukkit("27.1"))
  }

  @Test
  fun `every version create offers can be tested, and the default is one of them`() {
    assertTrue(Versions.PAPER_DEFAULT in Versions.PAPER)
    Versions.PAPER.forEach { assertNotNull(Versions.mockbukkit(it), it) }
  }

  @Test
  fun `run from class files, the CLI has no version of its own`() {
    assertEquals("dev", Versions.propelDev())
  }
}
