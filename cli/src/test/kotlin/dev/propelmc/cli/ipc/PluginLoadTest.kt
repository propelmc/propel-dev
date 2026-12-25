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
    assertTrue(failed("NoClassDefFoundError").contains("server's log"))
    assertTrue(loadFailureHint(LoadWaitResult.TimedOut)!!.contains("never reported back"))
    assertTrue(loadFailureHint(LoadWaitResult.ServerExited)!!.contains("crashed"))
  }
}
