package dev.propelmc.cli.config

import dev.propelmc.cli.testing.jarBytes
import dev.propelmc.cli.testing.writeJar
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StartupDownloadsTest {

  @TempDir lateinit var dir: File
  private val maven = "\u0000\u0001\u0000 https://repo1.maven.org/maven2/\u0001"

  private fun isIn(vararg entries: Pair<String, String>) =
      StartupDownloads.isIn(writeJar(File(dir, "plugin.jar"), *entries).toPath())

  private fun nested(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

  @Test
  fun `a class with the address of a repository tells of a download`() {
    assertTrue(isIn("a/Other.class" to "other", "a/Repositories.class" to maven))
    assertTrue(isIn("a/Paper.class" to "https://repo.papermc.io/repository/maven-public/"))
    assertTrue(isIn("a/Minecraft.class" to "https://libraries.minecraft.net"))
  }

  @Test
  fun `so does one in a jar within the plugin's`() {
    val inner = nested(jarBytes("b/B.class" to "other", "b/Repository.class" to maven))
    assertTrue(isIn("luckperms-bukkit.jarinjar" to inner), "LuckPerms has it so")
    assertTrue(isIn("lib/loader.JAR" to inner))
  }

  @Test
  fun `an address anywhere else does not`() {
    val inner = nested(jarBytes("b/B.class" to "other", "pom.xml" to maven))
    assertFalse(isIn("README.txt" to maven, "a.jar" to inner, "a/A.class" to "other"))
  }

  @Test
  fun `nor does the one of Minecraft's client, which BKCommonLib comes up without`() {
    for (address in
        listOf(
            "https://launchermeta.mojang.com/mc/game/version_manifest.json",
            "https://launcher.mojang.com/v1/objects/client.jar",
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
            "https://piston-data.mojang.com/v1/objects/client.jar",
        )) {
      assertFalse(isIn("a/MojangIO.class" to address), address)
    }
  }

  @Test
  fun `what cannot be read to its end may have one`() {
    val garbage = File(dir, "garbage.jar").apply { writeText("not a zip") }
    assertTrue(StartupDownloads.isIn(garbage.toPath()))
    val oldNames = ByteArrayOutputStream()
    ZipOutputStream(oldNames, Charsets.ISO_8859_1).use {
      it.putNextEntry(ZipEntry("caf\u00e9.txt"))
    }
    assertTrue(isIn("a.jar" to nested(oldNames.toByteArray())), "as Java 21 and later word it")
  }
}
