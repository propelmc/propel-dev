package dev.propelmc.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PropelTomlWriterTest {

  private val digest = "ab".repeat(32)
  private val paper = ServerSpec("paper", ServerSource.Managed("26.3"), eula = true)

  private fun assertRoundTrip(recipe: PropelToml) =
      assertEquals(recipe, PropelTomlReader.read(PropelTomlWriter.write(recipe)))

  @Test
  fun `a small recipe reads as one would write it`() {
    assertEquals(
        """
        # The test server.
        #
        # Commit it.

        plugins = ["modrinth:luckperms@5.5.71", "libs/Other.jar"]

        [server]
        type = "paper@26.3"
        eula = true

        [server.properties]
        motd = "Hi"
        view-distance = 6

        [[files]]
        src = "a.yml"
        dest = "plugins/A/config.yml"

        [snapshot]
        warmup = [
          { line = "lp sync", expect = "done", timeout = "1m30s" },
        ]

        """
            .trimIndent(),
        PropelTomlWriter.write(
            PropelToml(
                paper.copy(properties = mapOf("motd" to "Hi", "view-distance" to 6L)),
                plugins =
                    listOf(
                        PluginSource.Modrinth("luckperms", "5.5.71"),
                        PluginSource.Path("libs/Other.jar"),
                    ),
                files = listOf(FileCopy("a.yml", "plugins/A/config.yml")),
                snapshot =
                    SnapshotSpec(warmup = listOf(Warmup("lp sync", "done", HumanDuration(90_000)))),
            ),
            header = "The test server.\n\nCommit it.",
        ),
    )
  }

  @Test
  fun `a recipe that uses every field survives`() {
    assertRoundTrip(
        PropelToml(
            schema = 1,
            name = "full",
            server =
                paper.copy(
                    source = ServerSource.Url("https://x/s.jar"),
                    sha256 = digest,
                    properties = mapOf("level-name" to "arena", "pvp" to false, "seed" to -3L),
                    seedFiles = listOf(SeedFile("cache/a", "https://x/a", digest)),
                ),
            plugins =
                listOf(
                    PluginSource.Modrinth("a", "1"),
                    PluginSource.Url("https://x/p.jar", digest),
                    PluginSource.Path("libs"),
                ),
            files = listOf(FileCopy("a", "b"), FileCopy("c", "d", ifMissing = true)),
            world = "world",
            vm = VmSpec(4096, 4, 512, 128),
            java = JavaSpec("2G", listOf("-Da=b", "-Dc=" + "d".repeat(90))),
            network = NetworkSpec(listOf(1, 2), "nat", listOf("1.1.1.1")),
            snapshot =
                SnapshotSpec(
                    ready = "log:Done \\(\\d+",
                    warmup = listOf(Warmup("a"), Warmup("b", "c")),
                    settle = HumanDuration(0),
                    prep = false,
                    maxAge = HumanDuration(86_400_000),
                    debugExec = false,
                    warmupJoin = false,
                    bake = true,
                    layers = false,
                ),
            dev = DevSpec(25580, RequestedMode.NATIVE, listOf("LuckPerms")),
        )
    )
  }

  @Test
  fun `whether to bake, and in layers, is written only where somebody said it`() {
    for (said in listOf(true, false, null)) {
      val recipe = PropelToml(paper, snapshot = SnapshotSpec(bake = said, layers = said))
      assertRoundTrip(recipe)
      for (key in listOf("bake", "layers")) {
        assertEquals(said != null, "$key = $said" in PropelTomlWriter.write(recipe))
      }
    }
  }

  @Test
  fun `the other servers survive`() {
    assertRoundTrip(
        PropelToml(
            paper.copy(
                software = "fabric",
                source = ServerSource.Managed("26.3", loader = "0.20.1"),
                installer = "1.1.1",
            ),
            mods = listOf(PluginSource.Path("m.jar")),
        )
    )
    assertRoundTrip(PropelToml(paper.copy(source = ServerSource.Jar("server.jar"))))
    assertRoundTrip(
        PropelToml(
            ServerSpec(
                "velocity",
                ServerSource.Managed("4.3.1", build = 5),
                velocity =
                    mapOf(
                        "motd" to "x",
                        "ratio" to 0.5,
                        "empty" to emptyMap<String, Any>(),
                        "servers" to mapOf("my lobby" to "h:1", "try" to listOf("my lobby")),
                    ),
                forwardingSecretFile = "secret",
            )
        )
    )
  }

  @Test
  fun `text and keys are escaped`() {
    val nasty = "\"q\" \\ \n\r\t \u0001 \u007f é 😀"
    assertRoundTrip(
        PropelToml(paper.copy(properties = mapOf("motd" to nasty, "a key.with \"dots\"" to 1L)))
    )
  }

  @Test
  fun `a plugin the shorthand would misread is written as a table`() {
    // The first @ ends a project in the shorthand, and a colon ends a scheme.
    assertRoundTrip(
        PropelToml(
            paper,
            plugins =
                listOf(
                    PluginSource.Modrinth("we@ird", "1"),
                    PluginSource.Modrinth("a", "1@2"),
                    PluginSource.Path("libs:old/a.jar"),
                ),
        )
    )
  }

  @Test
  fun `a build is changed where the server is named, and nowhere else`() {
    val others =
        "# type = \"paper@26.3\"\n[server.properties]\ntype = \"paper@26.3\"\nlevel-type = \"flat\"\n"
    for (named in
        listOf(
            "server.type = 'paper@26.3#1'",
            "[server]\n\"type\"=\"paper@26.3\"",
            "server = { type = \"paper@26.3#1\", eula = true }",
        )) {
      val eula =
          if ("eula" in named) "" else if ("[" in named) "\neula = true" else "\nserver.eula = true"
      val rest = if ("{" in named) "" else others
      val text = "$named$eula\r\n$rest"
      val new = "\"paper@26.3#133\""
      assertEquals(
          text.replaceFirst(Regex("[\"']paper@26.3(#1)?[\"']"), new),
          PropelTomlWriter.withBuild(text, 133),
      )
    }
  }

  @Test
  fun `one that is named in another way is left to its owner`() {
    val text = "[server]\ntype = \"\"\"paper@26.3\"\"\"\neula = true\n"
    assertNull(PropelTomlWriter.withBuild(text, 133))
    assertNull(
        PropelTomlWriter.withBuild("[server]\ntype = \"paper\"\njar = \"a.jar\"\neula = true\n", 1)
    )
  }
}
