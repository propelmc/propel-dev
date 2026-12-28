package dev.propelmc.companion

import com.google.gson.JsonObject
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import java.util.logging.Level
import java.util.logging.Logger
import net.kyori.adventure.key.Key

/**
 * Holds the connection of a player for as long as [DeployLoginLatch] holds logins, from before the
 * server reads its first byte.
 *
 * The latch alone is too late for a plugin that has a say in the connection itself. ViaVersion puts
 * a translator into each new one, and without it the server refuses a client of another version
 * long before Bukkit hears of a login. In a normal server no connection is older than the plugins,
 * so whoever began to listen while one was held is told of it here, and only then is it read.
 *
 * The server list goes through at once: Propel asks for it to see that the server runs.
 */
class ConnectionHold(
    private val latch: DeployLoginLatch,
    private val listeners: ConnectionListeners,
    private val logger: Logger,
) {
  fun start() = listeners.add(Key.key("propel-dev", "hold"), ::hold)

  private fun hold(channel: Channel) {
    // Behind the handlers for the bytes of a proxy, and before the first that knows Minecraft's.
    if (channel.pipeline().get(FIRST_OF_MINECRAFT) == null) return
    channel.pipeline().addBefore(FIRST_OF_MINECRAFT, "propel-dev-hold", Held(listeners.all()))
  }

  /** A connection that the listeners in [told] know. */
  private inner class Held(private val told: List<Any>) : ChannelInboundHandlerAdapter() {
    private val bytes = Unpooled.buffer()
    private var waits = false

    override fun channelRead(context: ChannelHandlerContext, message: Any) {
      if (message !is ByteBuf) {
        context.fireChannelRead(message)
        return
      }
      try {
        bytes.writeBytes(message)
      } finally {
        message.release()
      }
      if (waits) return
      when (val start = LoginStart.of(bytes)) {
        LoginStart.Incomplete -> Unit
        LoginStart.Other -> readOn(context)
        is LoginStart.Player -> wait(context, start.name)
      }
    }

    private fun wait(context: ChannelHandlerContext, player: String) {
      waits = true
      context.channel().config().isAutoRead = false
      val wait = Runnable {
        val mayJoin = latch.letsIn(player)
        context.executor().execute { if (mayJoin) letIn(context) else turnAway(context) }
      }
      Thread(wait, "propel-dev login of $player").apply { isDaemon = true }.start()
    }

    private fun letIn(context: ChannelHandlerContext) {
      if (context.isRemoved) return // They left.
      try {
        val late = listeners.all().filter { now -> told.none { it === now } }
        late.forEach { listeners.tell(it, context.channel()) }
      } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        // As in a normal server, where nobody would get in: a plugin made for another version fails
        // with an Error, and has left the connection half done.
        logger.log(Level.WARNING, "A plugin failed on a player's connection, which ends it", e)
        context.close()
        return
      }
      readOn(context)
      context.channel().config().isAutoRead = true
    }

    /** From here on the server reads the connection itself, from its first byte. */
    private fun readOn(context: ChannelHandlerContext) {
      val held = bytes.retain()
      context.pipeline().remove(this)
      context.fireChannelRead(held)
      context.fireChannelReadComplete()
    }

    /** What the server itself sends to refuse a login: the same in every version. */
    private fun turnAway(context: ChannelHandlerContext) {
      if (context.isRemoved) return
      val reason = JsonObject().apply { addProperty("text", DeployLoginLatch.FAILED_MESSAGE) }
      val text = reason.toString().encodeToByteArray()
      val packet = Unpooled.buffer().writeByte(0).varint(text.size).writeBytes(text)
      val length = Unpooled.buffer().varint(packet.readableBytes())
      context
          .writeAndFlush(Unpooled.wrappedBuffer(length, packet))
          .addListener(ChannelFutureListener.CLOSE)
    }

    /** Also when the connection ends. */
    override fun handlerRemoved(context: ChannelHandlerContext) {
      bytes.release()
    }
  }

  private fun ByteBuf.varint(value: Int): ByteBuf {
    var rest = value
    while (rest > VARINT_MASK) {
      writeByte(rest and VARINT_MASK or VARINT_MORE)
      rest = rest ushr VARINT_BITS
    }
    return writeByte(rest)
  }

  private companion object {
    /** The handler that finds where a packet ends. */
    const val FIRST_OF_MINECRAFT = "splitter"

    const val VARINT_BITS = 7
    const val VARINT_MASK = 0x7F
    const val VARINT_MORE = 0x80
  }
}
