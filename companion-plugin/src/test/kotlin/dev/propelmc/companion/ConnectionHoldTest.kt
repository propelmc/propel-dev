package dev.propelmc.companion

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.papermc.paper.network.ChannelInitializeListener
import io.papermc.paper.network.ChannelInitializeListenerHolder as Holder
import java.util.logging.Logger
import net.kyori.adventure.key.Key
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit

class ConnectionHoldTest {
  private val log = Logger.getLogger("hold")
  private lateinit var latch: DeployLoginLatch

  @BeforeEach
  fun setUp() {
    latch = DeployLoginLatch(MockBukkit.mock().pluginManager, log)
    ConnectionHold(latch, checkNotNull(ConnectionListeners.find(javaClass.classLoader)), log)
        .start()
  }

  @AfterEach
  fun tearDown() {
    Holder.clear()
    MockBukkit.unmock()
  }

  /** A plugin that wants to be in each connection before the server reads from it. */
  private class Translator(private val fails: Boolean = false) : ChannelInitializeListener {
    val channels = mutableListOf<Channel>()

    override fun afterInitChannel(channel: Channel) {
      check(!fails) { "made to" }
      channels += channel
    }
  }

  private fun listen(name: String, listener: ChannelInitializeListener) =
      Holder.addListener(Key.key("test", name), listener)

  private fun connect(): EmbeddedChannel {
    val channel = EmbeddedChannel()
    channel.pipeline().addLast("splitter", ChannelInboundHandlerAdapter())
    Holder.callListeners(channel)
    return channel
  }

  private fun packet(content: ByteBuf.() -> Unit): ByteArray {
    val body = Unpooled.buffer().writeByte(0).apply(content)
    val bytes = ByteArray(body.readableBytes()).also { body.readBytes(it) }
    check(bytes.size < 0x80) { "needs a longer length" }
    return byteArrayOf(bytes.size.toByte()) + bytes
  }

  private fun ByteBuf.text(text: String) =
      writeByte(text.length).writeBytes(text.encodeToByteArray())

  private fun hello(wants: Int) = packet {
    writeByte(0x87).writeByte(0x06) // 775, in two bytes.
    text("localhost").writeShort(25565).writeByte(wants)
  }

  private fun login(name: String, wants: Int = 2) =
      hello(wants) + packet { text(name).writeLong(1).writeLong(2) }

  private fun EmbeddedChannel.send(bytes: ByteArray) = writeInbound(Unpooled.copiedBuffer(bytes))

  /** All that got to the server so far. */
  private fun EmbeddedChannel.arrived(): ByteArray =
      generateSequence { readInbound<ByteBuf>() }
          .fold(ByteArray(0)) { all, next ->
            all +
                ByteArray(next.readableBytes()).also { next.readBytes(it) }.also { next.release() }
          }

  private fun EmbeddedChannel.until(what: String, isSo: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!isSo()) {
      check(System.currentTimeMillis() < deadline) { "never: $what" }
      Thread.sleep(2)
      runPendingTasks()
    }
  }

  @Test
  fun `a plugin that came while a player was held gets into the connection before it is read`() {
    val (early, late) = Translator() to Translator()
    listen("early", early)
    latch.observe(1, pending = true)
    val channel = connect()
    val login = login("Alice")
    channel.send(login)
    channel.until("held") { latch.held == 1 }
    assertEquals(0, channel.arrived().size)

    listen("late", late)
    latch.complete()

    channel.until("let in") { channel.pipeline().get("propel-dev-hold") == null }
    assertEquals(login.toList(), channel.arrived().toList())
    assertEquals(listOf<Channel>(channel), late.channels)
    assertEquals(listOf<Channel>(channel), early.channels, "it had been told")
    assertTrue(channel.config().isAutoRead)
    channel.send(byteArrayOf(1, 2, 3))
    assertEquals(listOf<Byte>(1, 2, 3), channel.arrived().toList())
  }

  @Test
  fun `one whose bytes come one by one, and who was sent here by the last server, waits too`() {
    latch.observe(1, pending = true)
    val channel = connect()
    val login = login("Alice", wants = 3)
    login.forEach { channel.send(byteArrayOf(it)) }
    channel.until("held") { latch.held == 1 }

    latch.complete()

    channel.until("let in") { channel.pipeline().get("propel-dev-hold") == null }
    assertEquals(login.toList(), channel.arrived().toList())
  }

  @Test
  fun `the server list and what is no Minecraft at all never wait`() {
    latch.observe(1, pending = true)

    // To a server of Minecraft, these begin with a packet of 71 bytes.
    val browser =
        "GET / HTTP/1.1\r\nHost: localhost\r\nUser-Agent: somebody who took the wrong port"
    for (bytes in listOf(hello(wants = 1), browser.encodeToByteArray())) {
      val channel = connect()
      channel.send(bytes)
      assertEquals(bytes.toList(), channel.arrived().toList())
    }
  }

  @Test
  fun `Propel's warmup join does not wait`() {
    latch.observe(1, pending = true)
    val channel = connect()
    channel.send(login("PropelWarmup"))

    channel.until("let in") { channel.pipeline().get("propel-dev-hold") == null }
  }

  @Test
  fun `a failed deploy turns the player away in words that every version understands`() {
    latch.observe(1, pending = true)
    val channel = connect()
    channel.send(login("Alice"))
    channel.until("held") { latch.held == 1 }

    latch.fail()

    channel.until("closed") { !channel.isOpen }
    val sent = channel.readOutbound<ByteBuf>()
    val length = sent.readByte().toInt()
    assertEquals(length, sent.readableBytes())
    assertEquals(0, sent.readByte())
    assertEquals(length - 2, sent.readByte().toInt())
    assertEquals(
        """{"text":"Propel Dev: plugin failed to load — check terminal"}""",
        sent.toString(Charsets.UTF_8),
    )
    assertEquals(0, channel.arrived().size)
  }

  @Test
  fun `one who left does not come back, and a plugin that fails keeps nobody out`() {
    latch.observe(1, pending = true)
    val (gone, stays) = connect() to connect()
    gone.send(login("Alice"))
    stays.send(login("Bob"))
    stays.until("held") { latch.held == 2 }
    val late = Translator()
    listen("broken", Translator(fails = true))
    listen("late", late)
    gone.close()

    latch.complete()

    stays.until("let in") { stays.pipeline().get("propel-dev-hold") == null }
    gone.runPendingTasks()
    assertEquals(0, gone.arrived().size)
    assertEquals(listOf<Channel>(stays), late.channels)
  }

  @Test
  fun `a server without such listeners has none, and a connection without Minecraft is left alone`() {
    assertNull(ConnectionListeners.find(ClassLoader.getPlatformClassLoader()))
    val other = EmbeddedChannel()
    Holder.callListeners(other)
    assertNull(other.pipeline().get("propel-dev-hold"))
    assertFalse(Holder.getListeners().isEmpty())
  }
}
