package dev.propelmc.gradle

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

/**
 * Renders [value] so that YAML reads back exactly that string: plain where that is unambiguous,
 * double-quoted otherwise. The quotes matter for more than odd characters — an unquoted
 * `api-version: 1.20` is the number 1.2.
 */
internal fun yamlScalar(value: String): String =
    if (readsBackPlain(value)) value
    else
        buildString {
          append('"')
          for (c in value) {
            when {
              c == '"' || c == '\\' -> append('\\').append(c)
              c == '\n' -> append("\\n")
              c == '\t' -> append("\\t")
              c < ' ' -> append("\\x").append(c.code.toString(HEX).padStart(2, '0'))
              else -> append(c)
            }
          }
          append('"')
        }

/** Whether a plain [value] survives in both places it is written: after a key and in a `[list]`. */
private fun readsBackPlain(value: String): Boolean =
    '\n' !in value &&
        try {
          val yaml = Yaml(SafeConstructor(LoaderOptions()))
          yaml.load<Any?>("[$value]") == listOf(value) &&
              yaml.load<Any?>("key: $value") == mapOf("key" to value)
        } catch (_: YAMLException) {
          false
        }

private const val HEX = 16
