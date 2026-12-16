package dev.propelmc.cli.server

import com.google.gson.Gson
import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RemoteJar
import dev.propelmc.cli.propel.Blob
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelException
import dev.propelmc.cli.propel.ResolvePluginsRequest
import dev.propelmc.cli.propel.ResolvedPlugin
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException

/**
 * The jars of the plugins that a recipe names by where they are published, for whoever has to look
 * into them. Propel alone goes there: it finds, downloads and checks them, as for a build, and
 * hands them on. Each comes to this machine once.
 */
internal class RemoteJars(private val cache: DevCache) {

  /**
   * Null when nobody can tell which jars they are. Then the recipe's build either manages without
   * knowing, or says better what is wrong.
   */
  fun get(
      client: PropelClient,
      recipe: PropelToml,
      lock: String?,
  ): Map<PluginSource.Remote, RemoteJar>? {
    val wanted = remoteIn(recipe)
    if (wanted.isEmpty()) return emptyMap()
    val request = ResolvePluginsRequest.of(recipe.server.type, wanted, lock)
    return try {
      wanted.zip(fetch(client, request)).toMap()
    } catch (e: IOException) {
      e.rethrowInterrupt()
      when {
        e is PropelApiException && e.isAboutPlugins -> remembered(recipe, lock)
        e is PropelException -> throw e
        else -> null // This machine's disk does not take them.
      }
    }
  }

  /** The same from this machine alone, or null when one is not here. */
  fun remembered(recipe: PropelToml, lock: String?): Map<PluginSource.Remote, RemoteJar>? {
    val wanted = remoteIn(recipe)
    if (wanted.isEmpty()) return emptyMap()
    val request = ResolvePluginsRequest.of(recipe.server.type, wanted, lock)
    val known = cache.resolvedPlugins.find(digestOf(request))
    val resolved = known?.takeIf { it.size == wanted.size } ?: return null
    val jars = resolved.map { RemoteJar(it.filename, cache.blobs.find(it.digest) ?: return null) }
    return wanted.zip(jars).toMap()
  }

  private fun remoteIn(recipe: PropelToml) =
      recipe.plugins.filterIsInstance<PluginSource.Remote>().distinct()

  private fun fetch(client: PropelClient, request: ResolvePluginsRequest): List<RemoteJar> {
    val resolved = resolve(client, request)
    return try {
      download(client, resolved)
    } catch (e: PropelApiException) {
      if (e.code != PropelApiException.NOT_FOUND) throw e
      download(client, resolve(client, request)) // Propel tidied up in between.
    }
  }

  private fun resolve(client: PropelClient, request: ResolvePluginsRequest): List<ResolvedPlugin> =
      client.resolvePlugins(request).also { cache.resolvedPlugins.remember(digestOf(request), it) }

  private fun download(client: PropelClient, plugins: List<ResolvedPlugin>): List<RemoteJar> =
      plugins.map { plugin ->
        val file = cache.blobs.get(plugin.digest) { client.downloadBlob(plugin.digest, it) }
        RemoteJar(plugin.filename, file)
      }

  private fun digestOf(request: ResolvePluginsRequest): String =
      Blob.of(Gson().toJson(request).toByteArray()).sha256
}
