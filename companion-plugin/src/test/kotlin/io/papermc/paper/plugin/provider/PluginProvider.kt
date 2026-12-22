package io.papermc.paper.plugin.provider

/** Stands in for paper-server's, like the rest of this package. */
interface PluginProvider<T>

enum class ProviderStatus {
  INITIALIZED
}

interface ProviderStatusHolder {
  fun setStatus(status: ProviderStatus)
}
