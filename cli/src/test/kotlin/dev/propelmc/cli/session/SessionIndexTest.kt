package dev.propelmc.cli.session

import com.google.gson.JsonParser
import dev.propelmc.cli.testing.SessionOfItsOwn
import dev.propelmc.cli.testing.SessionOfItsOwn.Thing
import dev.propelmc.cli.testing.SessionTestBase
import dev.propelmc.cli.testing.startMain
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

internal class SessionIndexTest : SessionTestBase() {
  @TempDir lateinit var elsewhere: File
  private val sessions
    get() = cacheDir.resolve("sessions")

  private fun listed(): List<String> = sessions.toFile().list().orEmpty().sorted()

  private fun own() = sessions.resolve("${ServerHost.nameOf(project)}.json")

  /** What a session in [folder] has left, or has there while it runs. */
  private fun leave(folder: File, name: String = folder.name) {
    Files.createDirectories(sessions)
    val text = """{"project":${JsonParser.parseString("\"${folder.invariantSeparatorsPath}\"")}}"""
    Files.writeString(sessions.resolve("$name.json"), text)
  }

  /** A project where a session has been. */
  private fun projectAt(name: String): File {
    val folder = File(elsewhere.canonicalFile, name).apply { mkdirs() }
    checkNotNull(SessionLock.take(folder)).close()
    return folder
  }

  /** Until all of those that are left behind have been looked at. */
  private fun tidied() =
      awaiting("end of the tidying") {
        Thread.getAllStackTraces().keys.none { it.name == SessionIndex.THREAD }
      }

  @Test
  fun `a session is listed for as long as it runs, with its folder and nothing else`() {
    val session = beginAndWatch()
    val text = JsonParser.parseString(Files.readString(own())).asJsonObject
    assertEquals(setOf("project"), text.keySet())
    assertEquals(project.canonicalPath, text.get("project").asString)
    tidied()
    assertEquals(listOf(own().fileName.toString()), listed())
    session.stop()
    assertEquals(emptyList<String>(), listed())
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  fun `nobody else can read it`() {
    beginAndWatch()
    val permissions = Files.getPosixFilePermissions(own())
    assertEquals("rw-------", PosixFilePermissions.toString(permissions))
  }

  @Test
  fun `a home that cannot be written to is no reason to fail`() {
    Files.writeString(sessions, "a file where the directory goes")
    beginAndWatch().stop()
    assertSaid("Server started")
    assertNotSaid("Cannot write")
  }

  @Test
  fun `what killed ones have left goes with the next session, in whichever project`() {
    leave(projectAt("killed"))
    val runs = projectAt("runs").also(::leave)
    SessionLock.take(runs).use {
      beginAndWatch()
      tidied()
      assertEquals(listOf(own().fileName.toString(), "runs.json"), listed())
    }
  }

  @Test
  fun `where nobody can tell whether one runs, it is left alone, and so is the folder`() {
    val away = File(elsewhere, "away").also(::leave)
    // As where a disk is mounted that is away.
    val empty = File(elsewhere, "empty").apply { mkdirs() }.also(::leave)
    val without = File(elsewhere, "without").also(::leave)
    val state = File(without, ".propel").apply { mkdirs() }

    beginAndWatch()
    tidied()

    val left = listOf("away.json", "empty.json", "without.json", own().fileName.toString())
    assertEquals(left.sorted(), listed())
    assertFalse(away.exists())
    assertEquals(0, empty.list()?.size)
    assertEquals(0, state.list()?.size)
  }

  @Test
  fun `one that cannot be read keeps no other one`() {
    // Some come before it and some after, in whichever order the system lists them.
    leave(projectAt("killed-1"))
    val broken = listOf("", "{", "[]", """{"project":[1]}""", """{"project":"a\u0000b"}""")
    broken.forEachIndexed { i, text -> Files.writeString(sessions.resolve("$i.json"), text) }
    leave(projectAt("killed-2"))

    beginAndWatch()
    tidied()

    val left = broken.indices.map { "$it.json" } + own().fileName.toString()
    assertEquals(left.sorted(), listed())
  }

  /** Only another program can tell, as this one remembers what it has locked. */
  @Test
  fun `the session's own lock is held on to`() {
    val folder = elsewhere.canonicalFile
    val process = startMain(SessionOfItsOwn, "$folder", "$cacheDir", "${Thing.GO_WELL}")
    try {
      leave(projectAt("killed"))
      awaiting("session") { SessionRecord.read(folder)?.server != null }
      assertTrue(SessionLock.isHeld(folder))
    } finally {
      process.destroyForcibly().waitFor()
    }
  }
}
