package dev.propelmc.companion

import java.lang.instrument.Instrumentation

/**
 * The threads that the JVM is to run as it exits. It lists them nowhere, so this looks into its own
 * classes, which the agent opens. Without the agent there are none here.
 */
internal class ShutdownHooks(private val registered: () -> Collection<Thread>) {

  /**
   * Runs all hooks but those whose code is from one of [loaders] or is the JVM's own, and has the
   * JVM forget them. The name of one that is still not done after [timeoutMs], if there is one.
   */
  fun runExceptOf(loaders: Set<ClassLoader?>, timeoutMs: Long): String? {
    val deadline = System.currentTimeMillis() + timeoutMs
    val system =
        setOf(null, ClassLoader.getPlatformClassLoader(), ClassLoader.getSystemClassLoader())
    val hooks =
        registered()
            .filter { loaderOf(it) !in system + loaders }
            // False for one that somebody has taken back meanwhile.
            .filter(Runtime.getRuntime()::removeShutdownHook)
            // Its plugin may have run it by itself. That is no reason to leave out the others.
            .filter { it.state == Thread.State.NEW }
    hooks.forEach(Thread::start) // All at once, as the JVM does it.
    return hooks
        .firstOrNull {
          it.join((deadline - System.currentTimeMillis()).coerceAtLeast(1))
          it.isAlive
        }
        ?.name
  }

  /** Where the code that a [thread] is to run is from: its own class, or what it was given. */
  private fun loaderOf(thread: Thread): ClassLoader? {
    if (thread.javaClass != Thread::class.java) return thread.javaClass.classLoader
    return taskOf(thread)?.javaClass?.classLoader
  }

  private fun taskOf(thread: Thread): Any? =
      try {
        val holder = Thread::class.java.getDeclaredField("holder").open().get(thread)
        holder.javaClass.getDeclaredField("task").open().get(holder)
      } catch (_: ReflectiveOperationException) {
        null
      }

  companion object {
    fun ofThisJvm() = ShutdownHooks {
      AgentAccess.instrumentation()?.let(::openJavaLang)
      try {
        val hooks =
            Class.forName("java.lang.ApplicationShutdownHooks").getDeclaredField("hooks").open()
        // A copy, as whoever runs these takes them out.
        (hooks.get(null) as? Map<*, *>)?.keys?.filterIsInstance<Thread>().orEmpty()
      } catch (_: ReflectiveOperationException) {
        emptyList()
      }
    }

    private fun java.lang.reflect.Field.open() = apply {
      if (!trySetAccessible()) throw NoSuchFieldException("$this is closed")
    }

    private fun openJavaLang(instrumentation: Instrumentation) {
      val base = Any::class.java.module
      val mine = ShutdownHooks::class.java.module
      if (base.isOpen("java.lang", mine)) return
      val toMe = mapOf("java.lang" to setOf(mine))
      instrumentation.redefineModule(base, setOf(), mapOf(), toMe, setOf(), mapOf())
    }
  }
}
