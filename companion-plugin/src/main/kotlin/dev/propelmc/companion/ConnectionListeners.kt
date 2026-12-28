package dev.propelmc.companion

import io.netty.channel.Channel
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import net.kyori.adventure.key.Key

/**
 * Paper's `ChannelInitializeListenerHolder`: who hears of each new connection before its first byte
 * is read. That is where plugins such as ViaVersion put their own handlers into it. Paper's API
 * does not have it.
 */
class ConnectionListeners
private constructor(private val listener: Class<*>, private val holder: Class<*>) {
  private val onConnection: Method = listener.getMethod("afterInitChannel", Channel::class.java)
  private val listeners: Method = holder.getMethod("getListeners")

  /** Everybody who listens now, in the order they are told. */
  fun all(): List<Any> = (listeners.invoke(null) as Map<*, *>).values.filterNotNull()

  /** Tells one of [all] about [channel]. */
  fun tell(listener: Any, channel: Channel) {
    try {
      onConnection.invoke(listener, channel)
    } catch (e: InvocationTargetException) {
      throw e.targetException
    }
  }

  fun add(key: Key, onConnection: (Channel) -> Unit) {
    val proxy =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(listener)) { self, method, args ->
          when (method.name) {
            this.onConnection.name -> onConnection(args[0] as Channel)
            "equals" -> self === args[0]
            "hashCode" -> System.identityHashCode(self)
            else -> key.asString()
          }
        }
    holder.getMethod("addListener", Key::class.java, listener).invoke(null, key, proxy)
  }

  companion object {
    private const val PACKAGE = "io.papermc.paper.network"

    /** Null where the server has nothing like it. */
    fun find(server: ClassLoader): ConnectionListeners? =
        try {
          ConnectionListeners(
              server.loadClass("$PACKAGE.ChannelInitializeListener"),
              server.loadClass("$PACKAGE.ChannelInitializeListenerHolder"),
          )
        } catch (_: ReflectiveOperationException) {
          null
        }
  }
}
