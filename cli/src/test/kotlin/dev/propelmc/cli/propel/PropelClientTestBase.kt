package dev.propelmc.cli.propel

import dev.propelmc.cli.testing.FakePropelDaemon
import dev.propelmc.cli.testing.FakePropelDaemon.Reply
import dev.propelmc.cli.testing.FakePropelDaemon.Request
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir

/**
 * Tests of [PropelClient] against a daemon that answers with what the real one was captured to
 * answer. Each runs over both transports.
 */
abstract class PropelClientTestBase {

  @TempDir lateinit var temp: Path

  internal abstract fun daemon(answer: (Request) -> Reply): FakePropelDaemon

  internal fun <T> withClient(
      answer: (Request) -> Reply,
      timeouts: PropelClient.Timeouts = PropelClient.Timeouts(callMs = 10_000, idleMs = 10_000),
      token: String? = "secret",
      block: (PropelClient, FakePropelDaemon) -> T,
  ): T =
      daemon(answer).use { daemon ->
        PropelClient(daemon.target, token, timeouts = timeouts).use { block(it, daemon) }
      }

  internal fun unixDaemon(answer: (Request) -> Reply): FakePropelDaemon {
    assumeFalse(System.getProperty("os.name").startsWith("Windows"))
    return FakePropelDaemon.unix(answer)
  }
}
