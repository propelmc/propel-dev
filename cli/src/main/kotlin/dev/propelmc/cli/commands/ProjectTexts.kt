package dev.propelmc.cli.commands

import dev.propelmc.cli.Versions
import dev.propelmc.cli.commands.ProjectTemplates.IS_RUNNING

/** What a new project says to people, to coding agents and to GitHub. */
internal object ProjectTexts {

  /** What tries the plugin on a real server. The project's name is safe in a shell and in YAML. */
  private fun check(spec: ProjectSpec) =
      "propel run --exec \"${spec.command}\" --expect \"$IS_RUNNING\""

  fun readme(spec: ProjectSpec): String =
      """
      |# ${spec.displayName}
      |
      |A Paper plugin, developed with [Propel](https://github.com/propelmc/propel).
      |
      |```bash
      |propel dev        # start a server with the plugin, and reload on every save
      |./gradlew build   # run the tests and build the jar, in build/libs/
      |```
      |
      |With `propel install box` there are also clean servers, which take the jar that is in `build/libs/`:
      |
      |```bash
      |# Start one, run a command there, look for the answer, and throw the server away.
      |${check(spec)}
      |
      |propel box start  # one to join
      |```
      |
      |`propel.toml` describes the server. Commit it, and everybody gets the same one. It only starts with
      |`eula = true` there, by which you accept [Minecraft's EULA]($EULA_URL).
      |"""
          .trimMargin()

  fun workflow(spec: ProjectSpec): String =
      """
      |# Builds the plugin and tries it on a real server.
      |name: test
      |
      |on:
      |  push:
      |    branches: [main, master]
      |  pull_request:
      |
      |jobs:
      |  test:
      |    runs-on: ubuntu-latest
      |    steps:
      |      - uses: actions/checkout@v5
      |      - uses: actions/setup-java@v5
      |        with:
      |          distribution: temurin
      |          java-version: ${Versions.java(spec.paper.version)}
      |          cache: gradle
      |      # sh, because Git on Windows doesn't record that gradlew can be run.
      |      - run: sh gradlew build
      |      - uses: propelmc/propel@${Versions.PROPEL_ACTION}
      |      # The server of propel.toml, with the plugin that was just built. It needs eula = true there.
      |      - run: ${check(spec)}
      |"""
          .trimMargin()

  fun agents(spec: ProjectSpec): String {
    val sourceSet = if (spec.kotlin) "src/main/kotlin" else "src/main/java"
    return """
      |# ${spec.displayName}
      |
      |A Paper plugin. The code is in `$sourceSet`, its commands are declared in
      |`src/main/resources/plugin.yml`, and `propel.toml` describes the server it runs on.
      |
      |`./gradlew build` runs the tests and builds the jar, in `build/libs/`.
      |
      |## On a real server
      |
      |```bash
      |./gradlew -q build && ${check(spec)} --json
      |```
      |
      |starts a new server with the jar, runs the command there and removes the server again. `--expect` is a
      |regular expression for a line of the answer. Without it, only that the plugin starts and that the command
      |throws no exception is checked. Repeat `--exec` and `--expect` for more commands on the same server.
      |
      |For several changes in a row, `propel dev` keeps one server, and builds and loads each save by itself:
      |
      |```bash
      |propel dev --detach --timeout 90s --json  # returns once the server is ready
      |propel dev exec "${spec.command}" --expect "$IS_RUNNING" --json  # waits for the last save to be loaded
      |```
      |
      |- `--detach` is fine if one runs already, such as the user's in a terminal: it waits for that one. `started`
      |  in its answer, or in the `details` of its error, is `true` if this call has started the session. When you
      |  are done, run `propel dev stop` only if one of your calls has: otherwise you end the user's session.
      |- With exit code 10 the time is over, but the session goes on: `propel dev status --timeout 90s` waits for it
      |  again, and for the last save as well. The first start may take a minute or more.
      |- `propel dev reload` takes a fresh server. With `--fresh-world` it **deletes the dev world**, which nothing
      |  brings back: ask the user first. `propel dev logs --tail 50` shows what the server has logged.
      |
      |For all of these:
      |
      |- **Exit codes:** 0 passed, 10 the expected answer didn't come or the time was over, 11 the server failed,
      |  12 the build or the plugin failed, or a command threw an exception, 13 Propel's runtime doesn't answer or has no room, or a `propel dev`
      |  with other options runs here, 14 a wrong argument or setting, no `propel dev` runs here, or Propel Box
      |  isn't installed (`propel install box`).
      |- **Minecraft's EULA:** no server starts without `eula = true` in `propel.toml`. If it isn't there, ask the
      |  user. Never accept it yourself, there or with `--eula`.
      |- **Errors** with `--json`: `propel run` has them in its report on stdout, `propel dev` prints them on
      |  stderr.
      |- **`onEnable()`** runs once for `propel run`, while the server's snapshot is made. Later runs with the same
      |  jar start from there.
      |- `propel dev --help` and `propel box --help` have the rest. Stop each server that you started with
      |  `propel box start`. Don't change anything in `~/.propel`, and don't use `sudo`.
      |"""
        .trimMargin()
  }
}
