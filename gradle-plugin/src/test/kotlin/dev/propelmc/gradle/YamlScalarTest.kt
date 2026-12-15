package dev.propelmc.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.yaml.snakeyaml.Yaml

class YamlScalarTest {

  @ParameterizedTest
  @ValueSource(
      strings =
          ["TestPlugin", "com.example.Main", "1.0.0", "/hello <player>", "https://example.com"]
  )
  fun `an unambiguous value stays plain`(value: String) {
    assertEquals(value, yamlScalar(value))
  }

  @ParameterizedTest
  @ValueSource(
      strings =
          [
              "1.20",
              "true",
              "null",
              "",
              " padded ",
              "Fast: really",
              "a # comment",
              "Doe, Jane",
              "[bracketed]",
              "{braced",
              "say: \"hi\" \\ bye",
              "two\nlines",
              "tab:\t#there",
              "bell\u0007",
              "*alias",
              "@at",
          ]
  )
  fun `an ambiguous value is quoted and reads back exactly`(value: String) {
    val rendered = yamlScalar(value)
    assertEquals('"', rendered.first())
    assertEquals(mapOf("key" to value), Yaml().load<Any>("key: $rendered"))
    assertEquals(listOf(value), Yaml().load<Any>("[$rendered]"))
  }

  @Test
  fun `the api-version that motivated quoting would otherwise be a different number`() {
    assertEquals(mapOf("v" to 1.2), Yaml().load<Any>("v: 1.20"))
    assertEquals("\"1.20\"", yamlScalar("1.20"))
  }
}
