package dev.propelmc.companion.host

import com.google.gson.Gson
import dev.propelmc.cli.config.PluginDescriptor
import dev.propelmc.cli.config.PluginGraph as CliPluginGraph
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
      val (project, others) = names.map { random.plugin(it) }.let { it.first() to it.drop(1) }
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
    val sent = DevelopedPlugin("Shop", listOf("Market"), listOf("A"), listOf("B"), listOf("C"))
    assertEquals(
        PluginNode("Shop", listOf("Market"), listOf("A"), listOf("B"), listOf("C")),
        Gson().fromJson(Gson().toJson(sent), PluginNode::class.java),
    )
  }
}

internal fun PluginDescriptor.here() =
    PluginNode(name, provides, depend, softdepend, loadbefore, startsEarly)
