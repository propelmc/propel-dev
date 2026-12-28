package dev.propelmc.companion

import java.net.URLClassLoader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ShutdownHooksTest {
  private val registered = mutableListOf<Thread>()
  private val hooks = ShutdownHooks { registered.toList() }

  /** A thread of a class from a loader of its own, as a plugin's is. */
  private class Plugin(val loader: ClassLoader, val hook: Thread)

  class Hook(private val work: Runnable) : Thread() {
    override fun run() = work.run()
  }

  private fun plugin(work: () -> Unit): Plugin {
    val here = Hook::class.java.protectionDomain.codeSource.location
    val loader =
        object : URLClassLoader(arrayOf(here), javaClass.classLoader) {
          override fun loadClass(name: String, resolve: Boolean): Class<*> =
              if (name == Hook::class.java.name) findLoadedClass(name) ?: findClass(name)
              else super.loadClass(name, resolve)
        }
    val type = loader.loadClass(Hook::class.java.name)
    val hook = type.getConstructor(Runnable::class.java).newInstance(Runnable(work)) as Thread
    Runtime.getRuntime().addShutdownHook(hook)
    registered += hook
    return Plugin(loader, hook)
  }

  @AfterEach fun forget() = registered.forEach { Runtime.getRuntime().removeShutdownHook(it) }

  @Test
  fun `a plugin's hooks run once, and those of others and of the server stay`() {
    val ran = CopyOnWriteArrayList<String>()
    val ours = plugin { ran += "ours" }
    val other = plugin { ran += "other" }
    val servers = Hook { ran += "server's" }
    Runtime.getRuntime().addShutdownHook(servers)
    registered += servers

    repeat(2) { assertNull(hooks.runExceptOf(setOf(other.loader), timeoutMs = 5_000)) }

    assertEquals(listOf("ours"), ran)
    assertFalse(Runtime.getRuntime().removeShutdownHook(ours.hook), "the JVM has forgotten it")
  }

  @Test
  fun `one that its plugin has run itself does not keep the others from running`() {
    val ran = CopyOnWriteArrayList<String>()
    plugin { ran += "first" }
        .hook
        .apply {
          start()
          join()
        }
    plugin { ran += "second" }

    assertNull(hooks.runExceptOf(emptySet(), timeoutMs = 5_000))

    assertEquals(listOf("first", "second"), ran)
  }

  @Test
  fun `one that takes too long is named`() {
    val end = CountDownLatch(1)
    val slow = plugin { end.await() }.hook.apply { name = "slow" }

    assertEquals("slow", hooks.runExceptOf(emptySet(), timeoutMs = 20))

    end.countDown()
    slow.join()
  }

  @Test
  fun `where nobody opens the JVM's classes, there are none`() {
    plugin { error("made to") }

    assertNull(ShutdownHooks.ofThisJvm().runExceptOf(emptySet(), timeoutMs = 1_000))
  }
}
