# AGENTS.md

Guidance for coding agents working in this repository.

## What this is

Propel Dev (`propel-dev`) is the live development loop for Minecraft plugins on
[Propel](https://propelmc.dev), which restores servers from snapshots. Users reach it through
Propel's own CLI: `propel dev …` and `propel create …` run `propel-dev dev …` and
`propel-dev create …`.

The boundary: **Propel owns servers** (VMs, snapshots, downloading Paper and plugins, ports, logs)
and **Propel Dev owns the loop** (Gradle, file watching, patching, the dev world, scaffolding, the
terminal). Propel Dev uses nothing of Propel but its HTTP API and forwarded ports. Never add a
server process, a Paper download or a plugin registry client here.

**State:** milestone M1. The modules below work and are tested, but no session exists yet:
`propel dev` checks the project's configuration and exits 1. M2 adds the client for Propel's API
and the companion's token; M3 the loop itself.

## Build & test

```bash
./gradlew test detekt ktfmtCheck :cli:shadowJar   # the gate: run it before calling anything done
./gradlew ktfmtFormat                             # formats Kotlin and the build scripts
./gradlew :cli:test --tests "*.RecipeSynthesizerTest"
./propel-dev dev --help                           # runs the CLI jar built by :cli:shadowJar
./gradlew :gradle-plugin:publishToMavenLocal      # lets a created project find the Gradle plugin
```

The build runs on Java 21 or later. detekt is strict in every module: fix a finding, do not
suppress it, unless the rule is wrong for the case and a comment says why.

## Architecture

Four modules, all under `dev.propelmc`. Versions live in `gradle/libs.versions.toml`, shared build
logic in `buildSrc/`.

- **`cli`** — the program (Kotlin, Clikt). Carries the companion and the agent as `.bin` resources,
  because Shadow unpacks every `.jar` it finds.
  - `config/`: `PropelToml` and its strict reader and writer, and `RecipeSynthesizer`, which turns
    a project's recipe into the one the base snapshot is built from. **Mirrors Propel's
    `docs/recipe.md` and `recipe.rs`**: a new recipe field there needs one here, in the model, the
    reader, the writer and, if it has rules, `PropelTomlRules`.
  - `gradle/`: `GradleBridge` runs the user's build through the Gradle Tooling API and reads
    `build/propel/metadata.json`.
  - `instant/`: decides whether a rebuild can be patched into the running server (ADR 0005).
  - `ipc/`: the client side of the companion's socket.
  - `server/`: `CompanionJarRewriter` gives the companion the plugin's `depend`s.
  - `watch/`, `ui/`, `commands/`: file watching, terminal output, the Clikt commands.
- **`gradle-plugin`** — `id("dev.propelmc")` in a user's build. The `propel { }` block generates
  `plugin.yml`; `propelMetadata` and `propelMetadataFast` write `metadata.json`.
- **`companion-plugin`** — the Bukkit plugin in the base snapshot. Loads the developer's plugin once
  per server (ADR 0001), patches method bodies, reloads the dev world (ADR 0007), shows the build's
  state in the game.
- **`agent`** — a Java agent without dependencies that records the CRC32 of the bytes each class was
  defined from, which is what a patch is verified against.

## Invariants

- **The project's `propel.toml` is never changed by a session.** `RecipeSynthesizer` is pure and
  returns a new recipe.
- **What Propel would refuse, the reader refuses**, with every problem listed. No key is ignored
  and no default is made up: an absent field stays null.
- **The EULA is never accepted on the user's behalf**, not even by pressing Enter.
- **A patch is applied only when both sides agree on what is running.** When in doubt, escalate
  with a named reason: a needless swap is cheap, stale code is not.
- **One load per server.** There is no unload, and there must not be one.
- **The modules share no code.** The message types in `cli/ipc` and in the companion, the port, the
  warmup command and the agent's path are mirrored; a comment at each names its counterpart. Change
  both, and raise `PROTOCOL_VERSION` in both when a message's shape changes: a snapshot keeps the
  companion it was built with.
- **The session token is in no snapshot, file or log.**

## Terminal output

Everything printed goes through `TerminalUI`. Spacing comes from scopes, not from blank lines:

- `ui.block { … }` is one group of output. Its receiver is the `TerminalUI`, so `success(…)`,
  `info(…)`, `status(…)`, `warning(…)` and `error(…)` need no prefix. It closes itself, also on an
  exception.
- `ui.phase { … PhaseEnd.Watching }` is one round of the dev loop: it clears the footer of the round
  before and pins a new one. `Watching` after a success, `Waiting` after a failure, `None` when the
  program ends.
- Each block puts one blank line above itself. Two groups are two blocks. `blank()` is only for
  grouping within one.
- `ui.spin("…") { … }` shows a spinner, in the surrounding block if there is one.
- `serverLog()` prints a log line above the pinned footer and may be called from anywhere.
- A command calls `ui.endView()` in a `finally`.
- Helpers deep down print through the typed functions directly and inherit the open block.
- `beginBlock`, `endBlock` and `discardBlock` are implementation details.

Questions go through `InteractivePrompts`, which cancels with `PromptCancelledException`. A command
must also end when there is no terminal.

## Testing

**Aim for full coverage of every new module.** Before calling something done, go through each public
function, each error branch and each edge case, and name the test that covers it. A gap needs either
a test or a written reason.

**Parse real output, not output you made up.** A parser for something another program prints is
tested against a captured sample: the recipes in `cli/src/test/resources/recipes` are Propel's own,
the compiler errors in `fixtures/` come from real failed builds, and so do the protocol logs. Samples
written by hand are fine for edge cases only.

- `RecordingTerminal` records what was printed and can play key presses. It records writes, not the
  screen: a pinned footer that is redrawn appears several times.
- `RenderTestBase` runs a command in a temporary project, with a temporary home.
- `FakeCompanionSocket` is a companion over real TCP; `FakeCompanionLink` is one without a socket.
- MockBukkit stands in for Paper in the companion's tests. It does not show how a real server saves,
  unloads or remaps, so a change there also needs a run against a real one.

## Conventions

- Kotlin with a Java 21 toolchain, formatted by ktfmt; the agent is Java.
- [Conventional Commits](https://www.conventionalcommits.org/): `feat`, `fix`, `perf`, `refactor`,
  `docs`, `test`, `chore`, `ci`, `build`.
- No home directories, real names, email addresses or references to private notes in tracked files.
- Decisions that outlive a change go to `docs/adr/`.
