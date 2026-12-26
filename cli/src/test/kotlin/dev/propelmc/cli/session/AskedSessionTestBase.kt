package dev.propelmc.cli.session

import dev.propelmc.cli.testing.FakeCompanion
import dev.propelmc.cli.testing.SessionTestBase
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Timeout

/** Sessions, and other commands that want something of them. */
@Timeout(30) // They wait for the session however long that takes, and so would a broken one.
internal abstract class AskedSessionTestBase : SessionTestBase() {

  protected val other by lazy { RunningSession(project) }

  protected fun refusal(act: () -> Unit) = assertThrows(NoServerException::class.java, act)

  protected fun requests() =
      file(".propel").list().orEmpty().filter { SessionRequest.of(it) != null }

  protected fun takeStop() =
      assertEquals(
          listOf(SessionRequest.STOP),
          SessionRequest.takeAll(project).onEach { it.close() }.map { it.request },
      )

  /** The program ends once its session has. */
  protected fun <T> meanwhile(ask: RunningSession.() -> T): CompletableFuture<T> =
      CompletableFuture.supplyAsync {
        other.ask()
      }

  protected fun <T> CompletableFuture<T>.soon(): T = get(10, TimeUnit.SECONDS)

  /** Its data is in the server and here, and so is that of Trains, which it builds on. */
  protected fun beginWithData() {
    host.behavior = FakeCompanion.Behavior(dependencies = listOf("Trains"))
    beginAndWatch()
    for (path in listOf(HOUSE, SHOP, TRAIN)) serverWith(path, "kept")
  }

  /** Has the session take whatever there is. */
  protected fun look() {
    val port = checkNotNull(SessionRecord.read(project)?.port)
    assertEquals(LookRequests.Answer.LOOKED, LookRequests.ask(port, 1_000))
  }

  protected companion object {
    const val HOUSE = "world/region/r.0.0.mca"
    const val SHOP = "plugins/Shop/data.yml"
    const val TRAIN = "plugins/Trains/trains.yml"
  }
}
