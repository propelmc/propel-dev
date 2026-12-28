package dev.propelmc.companion.host

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class FreeMemoryTest {
  @TempDir lateinit var temp: Path

  @Test
  fun `takes what the kernel calls available, in MiB`() {
    val file = temp.resolve("meminfo")
    Files.writeString(
        file,
        "MemTotal:        1525068 kB\nMemFree:           32568 kB\nMemAvailable:     388908 kB\n",
    )
    assertEquals(379, FreeMemory.mib(file))
  }

  @Test
  fun `does not know where the kernel does not say it`() {
    assertNull(FreeMemory.mib(temp.resolve("none")))
    assertNull(FreeMemory.mib(Files.writeString(temp.resolve("old"), "MemFree: 1 kB\n")))
  }
}
