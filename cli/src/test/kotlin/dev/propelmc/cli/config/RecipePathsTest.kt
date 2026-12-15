package dev.propelmc.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RecipePathsTest {

  @Test
  fun `a confined path stays inside the project on every host`() {
    for (path in listOf("a", "a/b.jar", "./a", "a..b", "old:a")) {
      assertTrue(RecipePaths.isConfined(path), path)
    }
    for (path in listOf("", "/a", "\\a", "C:\\a", "c:a", "..", "a/../b", "a\\..\\b")) {
      assertFalse(RecipePaths.isConfined(path), "\"$path\"")
    }
  }

  @Test
  fun `spellings of one path normalize to the same`() {
    assertEquals("a/b", RecipePaths.normalize("a/b"))
    assertEquals("a/b", RecipePaths.normalize("./a//b/"))
    assertEquals("a/b", RecipePaths.normalize("a/./b"))
  }

  @Test
  fun `a path that names nothing inside has no normal form`() {
    for (path in listOf("", ".", "/a", "a/../b", "a\\b")) {
      assertNull(RecipePaths.normalize(path), "\"$path\"")
    }
  }
}
