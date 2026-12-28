package dev.propelmc.cli.session

import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import dev.propelmc.cli.commands.CleanCommand
import java.io.File
import java.nio.file.Path

/** The files in which a session says what it is at, for others and for the next one. */
internal object StateFiles {
  val gson: Gson =
      GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

  /** Where the project in [projectDir] has the one with this [name]. */
  fun pathIn(projectDir: File, name: String): Path =
      File(projectDir, CleanCommand.STATE_DIR).toPath().resolve(name)
}
