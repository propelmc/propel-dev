package dev.propelmc.companion

import io.netty.buffer.ByteBuf

/**
 * What the first bytes of a connection are, as far as [ConnectionHold] has to know. Every version
 * of Minecraft begins like this, so nothing here depends on one: a packet that tells what the
 * client wants, and from somebody who wants to join a second one that begins with their name.
 */
sealed interface LoginStart {
  /** The packets aren't there as a whole yet. */
  object Incomplete : LoginStart

  /** The server list, or nothing that a client of today sends. */
  object Other : LoginStart

  class Player(val name: String) : LoginStart

  companion object {
    private const val LOGIN = 2
    private const val TRANSFER = 3

    /** Longer than any of the two packets, and any address in them that a proxy made longer. */
    private const val MAX_PACKET = 32 * 1024
    private const val PORT_BYTES = 2
    private const val VARINT_BITS = 7
    private const val VARINT_MASK = 0x7F
    private const val VARINT_MAX_BYTES = 5

    /** Reads [bytes] from their start, and leaves them as they are. */
    fun of(bytes: ByteBuf): LoginStart {
      val rest = bytes.duplicate()
      return try {
        val hello = rest.packet() ?: return Incomplete
        hello.varint() // The protocol's version.
        hello.skipBytes(hello.length())
        hello.skipBytes(PORT_BYTES)
        val wants = hello.varint()
        if (wants != LOGIN && wants != TRANSFER) return Other
        val login = rest.packet() ?: return Incomplete
        Player(login.readSlice(login.length()).toString(Charsets.UTF_8))
      } catch (_: IndexOutOfBoundsException) {
        Other // A packet that ends too early, or is none.
      }
    }

    /** The next packet without its number, which has to be 0. Null when there's more to come. */
    private fun ByteBuf.packet(): ByteBuf? {
      val length = varintOrNull() ?: return null
      if (length !in 1..MAX_PACKET) throw IndexOutOfBoundsException("a packet of $length bytes")
      if (readableBytes() < length) return null
      val packet = readSlice(length)
      if (packet.varint() != 0) throw IndexOutOfBoundsException("another packet")
      return packet
    }

    private fun ByteBuf.length(): Int =
        varint().also {
          if (it !in 0..readableBytes()) throw IndexOutOfBoundsException("$it bytes")
        }

    private fun ByteBuf.varint(): Int =
        varintOrNull() ?: throw IndexOutOfBoundsException("half a number")

    /** Null when the bytes end before the number does. */
    private fun ByteBuf.varintOrNull(): Int? {
      var value = 0
      repeat(VARINT_MAX_BYTES) { index ->
        if (!isReadable) return null
        val byte = readByte().toInt()
        value = value or ((byte and VARINT_MASK) shl (index * VARINT_BITS))
        if (byte >= 0) return value
      }
      throw IndexOutOfBoundsException("a number without an end")
    }
  }
}
