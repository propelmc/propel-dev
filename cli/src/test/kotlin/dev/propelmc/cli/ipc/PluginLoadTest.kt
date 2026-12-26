package dev.propelmc.cli.ipc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PluginLoadTest {

  private fun failed(message: String) =
      loadFailureHint(LoadWaitResult.Failed(message, LoadReport()))!!

  @Test
  fun `every request has its own id`() {
    assertNotEquals(newRequestId(), newRequestId())
  }

  @Test
  fun `asking after a plugin of the server's own names no jar`() {
    val request = LoadRequest.ofServer("Shop")
    assertEquals("Shop" to "", request.pluginName to request.jarPath)
  }

  @Test
  fun `a load that worked needs no hint`() {
    assertNull(loadFailureHint(LoadWaitResult.Ok(LoadReport())))
  }

  @Test
  fun `each way to fail points somewhere else`() {
    val hints = listOf(LoadWaitResult.TimedOut, LoadWaitResult.ServerExited).map(::loadFailureHint)
    assertTrue(failed("NoClassDefFoundError").contains("whole error is in the log"))
    assertTrue(hints[0]!!.contains("never reported back"))
    assertTrue(hints[1]!!.contains("crashed"))
    assertTrue((hints + failed("x")).all { "'propel dev logs'" in it!! }, "$hints")
  }
}
