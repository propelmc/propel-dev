package dev.propelmc.cli.config

import org.tomlj.TomlArray
import org.tomlj.TomlTable

/**
 * Reads one TOML table strictly: a value of the wrong type, and any key nobody asked for, is a
 * problem rather than something ignored. A read that failed answers null and the caller goes on, so
 * that a file's mistakes are all reported at once.
 */
internal class TomlTableReader(
    private val table: TomlTable,
    /** The table's own path (`server.properties`), empty for the document. */
    private val path: String,
    val problems: MutableList<String>,
) {
  private val known = linkedSetOf<String>()

  fun string(key: String): String? = read(key, "a string")

  fun boolean(key: String): Boolean? = read(key, "true or false")

  fun integer(key: String): Long? = read(key, "an integer")

  fun requiredString(key: String): String? {
    if (key !in table.keySet()) problem(key, "missing")
    return string(key)
  }

  /** [parse] the string at [key]; null from it means [expected] was not met. */
  fun <T : Any> parsed(key: String, expected: String, parse: (String) -> T?): T? {
    val text = string(key) ?: return null
    return parse(text) ?: null.also { problem(key, "\"$text\" is not $expected") }
  }

  fun strings(key: String): List<String> = list(key, "a list of strings")

  fun integers(key: String): List<Long> = list(key, "a list of integers")

  /** Reads the table at [key] with [body], which must ask for every key it knows. */
  fun <T> table(key: String, body: TomlTableReader.() -> T): T? =
      read<TomlTable>(key, "a table")?.let { read(it, pathOf(key), body) }

  fun <T : Any> tables(key: String, body: TomlTableReader.() -> T?): List<T> =
      elements(key).mapIndexedNotNull { i, element ->
        if (element is TomlTable) read(element, "${pathOf(key)}[$i]", body)
        else null.also { problems += "${pathOf(key)}[$i]: must be a table" }
      }

  /** The elements of the list at [key], whatever their types. */
  fun elements(key: String): List<Any> = read<TomlArray>(key, "a list")?.toKotlinList().orEmpty()

  /** Every key of the table with its plain Kotlin value, marking them all as known. */
  fun everything(): Map<String, Any> {
    known += table.keySet()
    return table.toKotlinMap()
  }

  fun has(key: String): Boolean = key in table.keySet()

  fun problem(key: String, what: String) {
    problems += "${pathOf(key)}${lineOf(key)}: $what"
  }

  /** The value at [key] as it is, for a key that is only read to be refused. */
  fun value(key: String): Any? {
    known += key
    return table.get(listOf(key))
  }

  fun <T> read(table: TomlTable, path: String, body: TomlTableReader.() -> T): T {
    val reader = TomlTableReader(table, path, problems)
    val result = reader.body()
    reader.reportUnknownKeys()
    return result
  }

  fun reportUnknownKeys() {
    for (key in table.keySet() - known) {
      problem(key, "unknown key; expected one of ${known.joinToString()}")
    }
  }

  private inline fun <reified T> read(key: String, expected: String): T? {
    known += key
    val value = table.get(listOf(key)) ?: return null
    return value as? T ?: null.also { problem(key, "must be $expected") }
  }

  private inline fun <reified T> list(key: String, expected: String): List<T> {
    val elements = elements(key)
    if (elements.all { it is T }) return elements.filterIsInstance<T>()
    problem(key, "must be $expected")
    return emptyList()
  }

  private fun pathOf(key: String): String = if (path.isEmpty()) key else "$path.$key"

  private fun lineOf(key: String): String =
      table.inputPositionOf(listOf(key))?.let { " (line ${it.line()})" }.orEmpty()
}

internal fun TomlArray.toKotlinList(): List<Any> = (0 until size()).map { get(it) }

/** Nested tables as maps and arrays as lists, down to the scalar values. */
internal fun TomlTable.toKotlinMap(): Map<String, Any> =
    keySet().associateWith { key -> plain(checkNotNull(get(listOf(key)))) }

private fun plain(value: Any): Any =
    when (value) {
      is TomlTable -> value.toKotlinMap()
      is TomlArray -> value.toKotlinList().map(::plain)
      else -> value
    }
