package dev.propelmc.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HumanDurationTest {

  private fun millis(text: String) = HumanDuration.parse(text)?.millis

  @Test
  fun `every unit, alone and combined`() {
    assertEquals(250L, millis("250ms"))
    assertEquals(20_000L, millis("20s"))
    assertEquals(90_000L, millis("1m30s"))
    assertEquals(604_800_000L, millis("7d"))
    assertEquals(93_784_005L, millis("1d2h3m4s5ms"))
    assertEquals(0L, millis("0s"))
    assertEquals(60_005L, millis("1m5ms"))
  }

  @Test
  fun `anything else is refused`() {
    for (text in listOf("", "5", "s", "1.5s", "-1s", "1 s", "1s1m", "1s1s", "1S", "1w")) {
      assertNull(millis(text), "\"$text\"")
    }
  }

  @Test
  fun `a duration too long to count is refused, not wrapped`() {
    assertNull(millis("999999999999999999d"))
    assertNull(millis("99999999999999999999s"))
    assertNull(millis("9223372036854775807ms1s"))
    assertNull(millis("106751991167d9223372036854775807ms"))
  }

  @Test
  fun `one form is printed for every spelling`() {
    assertEquals("1m30s", HumanDuration.parse("90s").toString())
    assertEquals("1d", HumanDuration.parse("24h").toString())
    assertEquals("1s500ms", HumanDuration(1_500).toString())
    assertEquals("0s", HumanDuration.parse("0ms").toString())
  }
}
