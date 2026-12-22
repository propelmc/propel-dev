package io.papermc.paper.plugin.entrypoint

import io.papermc.paper.plugin.provider.PluginProvider

/** Stands in for paper-server's, which the tests' classpath lacks: same names and signatures. */
class LaunchEntryPointHandler {
  val registered = mutableListOf<PluginProvider<*>>()

  fun <T> register(entrypoint: Entrypoint<T>, provider: PluginProvider<T>) {
    check(entrypoint === Entrypoint.PLUGIN)
    registered += provider
  }

  companion object {
    @JvmField val INSTANCE = LaunchEntryPointHandler()
  }
}

/** See [LaunchEntryPointHandler]. */
class Entrypoint<T> private constructor() {
  companion object {
    @JvmField val PLUGIN = Entrypoint<Any>()
  }
}
