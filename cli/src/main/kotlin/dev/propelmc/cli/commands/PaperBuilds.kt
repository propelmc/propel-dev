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
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** PaperMC answered, and has nothing that Propel would take. [wayOut] is what to do about it. */
internal class NoPaperException(message: String, val wayOut: String?) : IOException(message)

/** The builds that PaperMC has published, by the service that Propel downloads them from. */
internal class PaperBuilds(
    private val service: String = "https://fill.papermc.io/v3",
    private val timeout: Duration = PATIENCE,
) {
  /**
   * The newest stable build of [software] for Minecraft [version], which is what Propel takes where
   * a recipe names none. Throws an [IOException] that says why it is not known, and a
   * [NoPaperException] when there is none.
   */
  fun newest(software: String, version: String): Long {
    val name = "${software.replaceFirstChar(Char::uppercase)} $version"
    val answer = get("$service/projects/$software/versions/$version/builds?channel=STABLE")
    val builds = if (answer.statusCode() == OK) read(answer.body()) else emptyList()
    return builds.maxOrNull()
        ?: throw when (answer.statusCode()) {
          OK ->
              NoPaperException(
                  "PaperMC has only experimental builds of $name so far",
                  "Propel takes one of those only by its number: \"$software@$version#NUMBER\". " +
                      "They are on papermc.io/downloads",
              )
          NOT_FOUND -> NoPaperException("PaperMC has no $name", wayOut = null)
          else -> IOException("$SERVICE says ${answer.statusCode()}")
        }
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
            // PaperMC asks for one that names the program.
            .header("User-Agent", "propel-dev/${Versions.propelDev()} (+$HOME_PAGE)")
            .build()
    val client = HttpClient.newHttpClient()
    try {
      // A limit of the request's own would end with the headers.
      val answer = client.sendAsync(request, BodyHandlers.ofString())
      return answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
      throw IOException("$SERVICE was not reached", e)
    } catch (e: TimeoutException) {
      throw IOException("$SERVICE took too long", e)
    } finally {
      client.shutdownNow()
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
