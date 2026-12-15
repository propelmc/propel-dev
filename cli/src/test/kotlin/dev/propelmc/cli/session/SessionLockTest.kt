package dev.propelmc.cli.session

import java.io.File
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
}
