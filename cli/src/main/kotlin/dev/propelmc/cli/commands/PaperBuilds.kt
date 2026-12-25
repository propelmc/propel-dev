package dev.propelmc.cli.commands

import com.google.gson.Gson
import com.google.gson.JsonParseException
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.ServerSpec
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration

/** The builds that PaperMC has published, by the service that Propel downloads them from. */
internal class PaperBuilds(
    private val service: String = "https://fill.papermc.io/v3",
    private val timeout: Duration = PATIENCE,
) {
  /**
   * The newest stable build of [software] for Minecraft [version], which is what Propel takes where
   * a recipe names none. Throws an [IOException] that says why it is not known.
   */
  fun newest(software: String, version: String): Long {
    val name = "$software $version"
    val answer = get("$service/projects/$software/versions/$version/builds?channel=STABLE")
    val builds = if (answer.statusCode() == OK) read(answer.body()) else emptyList()
    return builds.maxOrNull()
        ?: throw IOException(
            when (answer.statusCode()) {
              OK -> "there is no stable build of $name yet"
              NOT_FOUND -> "there is no $name"
              else -> "$SERVICE says ${answer.statusCode()}"
            }
        )
  }

  private fun read(list: String): List<Long> {
    val builds: Array<Build>? =
        try {
          Gson().fromJson(list, Array<Build>::class.java)
        } catch (_: JsonParseException) {
          null
        }
    return builds?.map { it.id }?.takeIf { ids -> ids.all { it > 0 } }
        ?: throw IOException("$SERVICE gave no list")
  }

  private data class Build(val id: Long = 0)

  private fun get(url: String): HttpResponse<String> {
    val request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            // PaperMC asks for one that names the program.
            .header("User-Agent", "propel-dev/${Versions.propelDev()} (+$HOME_PAGE)")
            .build()
    return try {
      HttpClient.newBuilder().connectTimeout(timeout).build().use {
        it.send(request, BodyHandlers.ofString())
      }
    } catch (e: IOException) {
      throw IOException("$SERVICE was not reached", e)
    }
  }

  companion object {
    /** The servers that are PaperMC's own and load Bukkit plugins. */
    val SOFTWARE = setOf(ServerSpec.PAPER, ServerSpec.FOLIA)

    private const val SERVICE = "papermc.io, which knows them,"
    private val PATIENCE = Duration.ofSeconds(5)
    private const val HOME_PAGE = "https://github.com/propelmc/propel-dev"
    private const val OK = 200
    private const val NOT_FOUND = 404
  }
}
