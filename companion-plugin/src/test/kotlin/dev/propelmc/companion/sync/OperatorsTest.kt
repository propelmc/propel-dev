package dev.propelmc.companion.sync

import com.google.gson.JsonParser
import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.OfflinePlayerMock

class OperatorsTest {

  private lateinit var server: ServerMock
  private lateinit var operators: Operators
  private val alice = UUID(1, 1)
  private val bob = UUID(2, 2)

  @BeforeEach
  fun setUp() {
    server = MockBukkit.mock()
    operators = Operators(server)
    // A real server takes any UUID; MockBukkit has to know the player.
    for ((uuid, name) in mapOf(alice to null, bob to "Bob")) {
      server.playerList.addOfflinePlayer(OfflinePlayerMock(uuid, name ?: ""))
    }
  }

  @AfterEach
  fun tearDown() {
    MockBukkit.unmock()
  }

  private fun entry(uuid: UUID, name: String) = """{"uuid":"$uuid","name":"$name"}"""

  @Test
  fun `makes exactly the listed players operators`() {
    server.getOfflinePlayer(bob).isOp = true

    operators.replaceWith("[${entry(alice, "Alice")}]")

    assertEquals(setOf(alice), server.operators.map { it.uniqueId }.toSet())
  }

  @Test
  fun `gives back what it got, in an order of its own`() {
    operators.replaceWith("[${entry(bob, "Bob")},${entry(alice, "Alice")}]")

    val exported = JsonParser.parseString(operators.export()).asJsonArray

    assertEquals(
        listOf(alice, bob).map { "$it" },
        exported.map { it.asJsonObject.get("uuid").asString },
    )
    // The server does not know Alice's name, as she has not joined it.
    assertEquals(listOf("Alice", "Bob"), exported.map { it.asJsonObject.get("name").asString })
  }

  @Test
  fun `what it gives back makes them operators on a server that starts with it`() {
    operators.replaceWith("[${entry(bob, "Bob")}]")

    val bob = JsonParser.parseString(operators.export()).asJsonArray.single().asJsonObject

    // A server that reads a list without a level makes its players operators who may do nothing.
    assertEquals(4, bob.get("level").asInt)
    assertEquals(false, bob.get("bypassesPlayerLimit").asBoolean)
  }

  @Test
  fun `an empty list is one too`() {
    server.getOfflinePlayer(bob).isOp = true

    operators.replaceWith("[]")

    assertEquals("[]\n", operators.export())
  }

  @Test
  fun `takes the server's own file`() {
    operators.replaceWith(
        """[{"uuid":"$alice","name":"Alice","level":4,"bypassesPlayerLimit":false}]"""
    )

    assertEquals(listOf(alice), server.operators.map { it.uniqueId })
  }

  @ParameterizedTest
  @ValueSource(
      strings = ["{}", "[", "[1]", "[{}]", """[{"uuid":"me"}]""", """[{"uuid":{"a":1}}]"""]
  )
  fun `refuses anything else and changes nothing`(json: String) {
    server.getOfflinePlayer(bob).isOp = true

    assertThrows(IOException::class.java) { operators.replaceWith(json) }

    assertEquals(listOf(bob), server.operators.map { it.uniqueId })
  }
}
