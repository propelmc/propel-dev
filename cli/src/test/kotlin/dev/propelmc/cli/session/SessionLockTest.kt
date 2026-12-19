package dev.propelmc.cli.session

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SessionLockTest {

  @TempDir lateinit var project: File

  @Test
  fun `one at a time, and the next after it`() {
    val first = SessionLock.take(project)
    assertNotNull(first)
    assertNull(SessionLock.take(project))

    first!!.close()

    assertNotNull(SessionLock.take(project)?.also { it.close() })
  }

  @Test
  fun `who only looks takes nothing and leaves nothing`() {
    assertFalse(SessionLock.isHeld(project))
    assertEquals(0, project.list()?.size)
    val session = checkNotNull(SessionLock.take(project))
    assertTrue(SessionLock.isHeld(project))
    session.close()
    assertFalse(SessionLock.isHeld(project))
    assertNotNull(SessionLock.take(project)?.also { it.close() })
  }
}
