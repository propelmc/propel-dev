package dev.propelmc.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SnapshotTuningTest {

  private fun tuning(vararg environment: Pair<String, String>) =
      SnapshotTuning.of(mapOf(*environment))

  @Test
  fun `the environment has the last word on the memory`() {
    assertEquals(1536, tuning().memoryMib)
    assertEquals(1536, tuning("PROPEL_DEV_MEMORY_MIB" to " ").memoryMib)
    assertEquals(3072, tuning("PROPEL_DEV_MEMORY_MIB" to "3072").memoryMib)
    assertEquals(0, tuning("PROPEL_DEV_MEMORY_MIB" to "3G").memoryMib, "which is refused later")
  }

  @Test
  fun `a world is only loaded first for whoever asks`() {
    assertFalse(tuning().warmupWorld)
    assertFalse(tuning("PROPEL_DEV_WARMUP_WORLD" to "0").warmupWorld)
    assertTrue(tuning("PROPEL_DEV_WARMUP_WORLD" to "1").warmupWorld)
  }
}
