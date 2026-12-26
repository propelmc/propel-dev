package dev.propelmc.companion.host

import com.google.gson.Gson
import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginGraph as CliPluginGraph
import dev.propelmc.cli.gradle.ProjectMetadata
import dev.propelmc.cli.ipc.DevelopedPlugin
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The CLI and the companion have to come to the same, whoever of them looks at the plugins. */
class PluginGraphMirrorTest {
  private val names = listOf("Shop", "A", "B", "C", "D", "E")

  private fun Random.some(): List<String> =
      names.filter { nextInt(5) == 0 }.map { if (nextInt(4) == 0) it.lowercase() else it }

  private fun Random.plugin(name: String) =
      PluginDescriptor(
          name,
          provides = if (nextInt(6) == 0) listOf("${name}2") else emptyList(),
          depend = some(),
          softdepend = some(),
          loadbefore = some(),
          startsEarly = nextInt(4) == 0,
      )

  @Test
  fun `both tell the same of any plugins`() {
    repeat(5_000) { seed ->
      val random = Random(seed)
      val others = names.drop(1).map { random.plugin(it) }
      val project = random.plugin(names.first()).copy(keepData = random.some())
      val stuck = others.filter { random.nextInt(5) == 0 }.map { it.name }
      val there = CliPluginGraph(others, project)
      val here = PluginGraph(others.map { it.here() }, project.here())

      val waiting = there.waiting { it.name !in stuck }
      assertEquals(waiting, here.waiting { it.name !in stuck }, "seed $seed")
      val order = there.inLoadOrder()
      assertEquals(order.map { it.here() }, here.inLoadOrder(), "seed $seed")
      assertEquals(
          order.map { there.startOf(it).name },
          here.inLoadOrder().map { here.startOf(it).name },
          "seed $seed",
      )
    }
  }

  @Test
  fun `the companion reads the plugin that the CLI describes`() {
    val project =
        ProjectMetadata(
            jarPath = "",
            paperVersion = "",
            mainClass = "",
            pluginName = "Shop",
            version = "",
            depend = listOf("A"),
            softdepend = listOf("B"),
            loadbefore = listOf("C"),
            provides = listOf("Market"),
            keepData = listOf("D"),
        )
    val sent = Gson().toJson(DevelopedPlugin.of(project))
    assertEquals(project.descriptor.here(), Gson().fromJson(sent, PluginNode::class.java))
  }
}

internal fun PluginDescriptor.here() =
    PluginNode(name, provides, depend, softdepend, loadbefore, keepData, startsEarly)
