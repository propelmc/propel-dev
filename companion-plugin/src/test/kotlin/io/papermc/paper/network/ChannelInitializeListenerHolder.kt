package io.papermc.paper.network

import io.netty.channel.Channel
import net.kyori.adventure.key.Key

/** Stands in for the server's, which its API does not have. */
interface ChannelInitializeListener {
  fun afterInitChannel(channel: Channel)
}

object ChannelInitializeListenerHolder {
  private val all = LinkedHashMap<Key, ChannelInitializeListener>()

  @JvmStatic
  fun addListener(key: Key, listener: ChannelInitializeListener) {
    all[key] = listener
  }

  @JvmStatic fun getListeners(): Map<Key, ChannelInitializeListener> = all.toMap()

  fun clear() = all.clear()

  /** What the server does with each new connection. */
  fun callListeners(channel: Channel) = all.values.forEach { it.afterInitChannel(channel) }
}
