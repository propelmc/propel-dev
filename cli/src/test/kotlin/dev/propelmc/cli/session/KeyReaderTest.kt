package dev.propelmc.cli.session

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.jline.utils.NonBlockingReader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KeyReaderTest {

  private val typed = LinkedBlockingQueue<Int>()
  private val keys = CopyOnWriteArrayList<Key>()

  /** Types [text] and returns what came of it by the end of the input. */
  private fun keysOf(text: String): List<Key> {
    val ended = CountDownLatch(1)
    text.forEach { typed += it.code }
    typed += NonBlockingReader.EOF
    KeyReader(
            { typed.take().also { if (it == NonBlockingReader.EOF) ended.countDown() } },
            keys::add,
        )
        .use { assertTrue(ended.await(5, TimeUnit.SECONDS)) }
    return keys.toList()
  }

  @Test
  fun `a letter and Enter is a key, in either case`() {
    assertEquals(
        listOf(Key.SWAP, Key.RESET_WORLD, Key.RESET_DEPENDENCIES, Key.SWAP),
        keysOf("s\nr\rd\n S \n"),
    )
  }

  @Test
  fun `nothing else means anything`() {
    assertEquals(emptyList<Key>(), keysOf("\nstop\nx\nrs\nr"))
  }

  @Test
  fun `a key typed after the end is ignored`() {
    val asked = CountDownLatch(2)
    val reader =
        KeyReader(
            {
              asked.countDown()
              typed.poll(it, TimeUnit.MILLISECONDS) ?: NonBlockingReader.READ_EXPIRED
            },
            keys::add,
        )
    assertTrue(asked.await(5, TimeUnit.SECONDS), "it goes on after a wait without a key")
    reader.close()
    typed += listOf('s'.code, '\n'.code)
    Thread.sleep(300)
    assertEquals(emptyList<Key>(), keys.toList())
  }

  @Test
  fun `a terminal that is gone ends it, and what was typed before still counts`() {
    var asked = 0
    val gone = CountDownLatch(1)
    "s\n".forEach { typed += it.code }
    KeyReader(
            {
              asked++
              typed.poll()
                  ?: run {
                    gone.countDown()
                    throw IOException("Input/output error")
                  }
            },
            keys::add,
        )
        .use {
          assertTrue(gone.await(5, TimeUnit.SECONDS))
          Thread.sleep(50)
        }
    assertEquals(listOf(Key.SWAP), keys.toList())
    assertEquals(3, asked, "nobody asks it again")
  }
}
