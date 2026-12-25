package dev.propelmc.cli.instant

/** Which libraries' methods run what they are given a single time, now or later. */
internal object RunsOnce {
  /** Now, or as the server starts. All methods where empty. */
  private val AT_ONCE =
      mapOf(
          "java/util/stream/" to emptySet(),
          "java/util/Optional" to emptySet(),
          "java/" to
              setOf(
                  "forEach",
                  "removeIf",
                  "replaceAll",
                  "sort",
                  "compute",
                  "computeIfAbsent",
                  "computeIfPresent",
                  "merge",
              ),
          // `by lazy`
          "kotlin/LazyKt" to setOf("lazy"),
          // Commands and the like, which the server asks for as it starts.
          "io/papermc/paper/plugin/lifecycle/" to setOf("registerEventHandler", "newHandler"),
      )

  /** Soon, on the server's thread. */
  private val TASKS =
      mapOf(
          "org/bukkit/scheduler/" to setOf("runTask", "runTaskLater", "scheduleSyncDelayedTask"),
      )

  /** Off the server's thread, where one may loop for as long as the plugin runs. */
  private val THREADS =
      mapOf(
          "java/lang/Thread" to setOf("<init>", "start", "unstarted", "startVirtualThread"),
          "java/util/concurrent/CompletableFuture" to emptySet(),
          "java/util/concurrent/" to setOf("execute", "submit", "schedule"),
          "org/bukkit/scheduler/" to
              setOf(
                  "runTaskAsynchronously",
                  "runTaskLaterAsynchronously",
                  "scheduleAsyncDelayedTask",
              ),
          // Of the four schedulers, only one is off the server's thread. The names are the same.
          "io/papermc/paper/threadedregions/scheduler/" to
              setOf("run", "runDelayed", "runNow", "execute"),
      )

  fun isOnce(type: String, method: String) = isAmong(AT_ONCE, type, method) || isLater(type, method)

  /** Whether the caller goes on meanwhile. */
  fun isLater(type: String, method: String) = isAmong(TASKS, type, method) || isThread(type, method)

  fun isThread(type: String, method: String) = isAmong(THREADS, type, method)

  private fun isAmong(takers: Map<String, Set<String>>, type: String, method: String) =
      takers.any { (types, names) ->
        type.startsWith(types) && (names.isEmpty() || method in names)
      }
}
