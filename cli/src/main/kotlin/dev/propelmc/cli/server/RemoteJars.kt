package dev.propelmc.cli.server

import dev.propelmc.cli.config.PluginSource
import dev.propelmc.cli.config.PropelToml
import dev.propelmc.cli.config.RemoteJar
import dev.propelmc.cli.propel.Features
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelClient
import dev.propelmc.cli.propel.PropelException
import dev.propelmc.cli.propel.PropelProtocolException
import dev.propelmc.cli.propel.ResolvePluginsRequest
import dev.propelmc.cli.propel.ResolvedPlugin
import dev.propelmc.cli.util.rethrowInterrupt
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The jars of the plugins that a recipe names by where they are published, for whoever has to look
 * into them. Propel alone goes there: it finds, downloads and checks them, as for a build, and
 * hands them on. Each comes to this machine once.
 */
internal class RemoteJars(private val cache: DevCache) {
  /** The requests that Propel has answered here, by their digests. */
  private val answered = ConcurrentHashMap.newKeySet<String>()

  /**
   * Nobody is asked for jars that are here: a recipe names an exact version, or the digest. An
   * author can still replace the file of a version, so a refresh asks for them once. [onLookup] is
   * called before Propel is asked, which may take a while.
   *
   * Null when nobody can tell which jars they are. Then the recipe's build either manages without
   * knowing, or says better what is wrong. A runtime without [Features.PLUGINS_RESOLVE] is not
   * asked: they are what this machine knew of them.
   */
  fun get(
      client: PropelClient,
      recipe: PropelToml,
      lock: String?,
      onLookup: () -> Unit = {},
  ): Map<PluginSource.Remote, RemoteJar>? {
    if (remoteIn(recipe).isEmpty()) return emptyMap()
    if (!client.features.resolvesPlugins) return remembered(recipe, lock)
    val request = digestOf(requestOf(recipe, lock))
    if (!cache.isRefresh || request in answered) {
      remembered(recipe, lock)?.let {
        return it
      }
    }
    onLookup()
    return lookUp(client, recipe, lock).also { answered += request }
  }

  private fun lookUp(
      client: PropelClient,
      recipe: PropelToml,
      lock: String?,
  ): Map<PluginSource.Remote, RemoteJar>? {
    val wanted = remoteIn(recipe)
    return try {
      wanted.zip(fetch(client, requestOf(recipe, lock))).toMap()
    } catch (e: IOException) {
      e.rethrowInterrupt()
      when {
        e is PropelApiException && e.isAboutPlugins -> remembered(recipe, lock)
        // A jar's name, say, that Propel takes and Propel Dev doesn't.
        e is PropelProtocolException -> remembered(recipe, lock)
        e is PropelException -> throw e
        else -> null // This machine's disk does not take them.
      }
    }
  }

  /** The same from this machine alone, or null when one is not here. */
  fun remembered(recipe: PropelToml, lock: String?): Map<PluginSource.Remote, RemoteJar>? {
    val wanted = remoteIn(recipe)
    if (wanted.isEmpty()) return emptyMap()
    val known = cache.resolvedPlugins.find(digestOf(requestOf(recipe, lock)))
    val resolved = known?.takeIf { it.size == wanted.size } ?: return null
    val jars = resolved.map { RemoteJar(it.filename, cache.blobs.find(it.digest) ?: return null) }
    return wanted.zip(jars).toMap()
  }

  private fun remoteIn(recipe: PropelToml) =
      recipe.plugins.filterIsInstance<PluginSource.Remote>().distinct()

  private fun requestOf(recipe: PropelToml, lock: String?) =
      ResolvePluginsRequest.of(recipe.server.type, remoteIn(recipe), lock)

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
      plugins
          .map { plugin ->
            val file = cache.blobs.get(plugin.digest) { client.downloadBlob(plugin.digest, it) }
            RemoteJar(plugin.filename, file)
          }
          .also { cache.tidy() }
}
