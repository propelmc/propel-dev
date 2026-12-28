# AGENTS.md

Guidance for coding agents working in this repository.

## What this is

Propel Dev (`propel-dev`) is the live development loop for Minecraft plugins on
[Propel](https://github.com/propelmc/propel), which restores servers from snapshots. Users reach it through
Propel's own CLI, which installs it as its `dev` module: `propel dev ARGS…` runs `propel-dev ARGS…`,
with `PROPEL_BIN`, `PROPEL_ENGINE`, `PROPEL_HOME`, `PROPEL_HOST`, `PROPEL_JSON`, `PROPEL_QUIET` and
`PROPEL_VERBOSE` set as the user's `propel` has them, and `propel doctor` runs `propel-dev --doctor
--json` (`commands/Doctor`). The runtime is the engine binary (`propel-engine`), which Propel Dev
only ever runs as `connect --json`; a user is never told to run it, only `propel doctor` or `propel
update`.

The boundary: **Propel owns servers** (VMs, snapshots, downloading Paper and plugins, ports, logs)
and **Propel Dev owns the loop** (Gradle, file watching, patching, the dev world, scaffolding, the
terminal). Propel Dev uses nothing of Propel but its HTTP API and forwarded ports. Never add a
server process, a Paper download or a plugin registry client here. `commands/PaperBuilds` only asks PaperMC
for a number: the newest build of a version, which a new `propel.toml` names.

What all modules of Propel do alike is in `docs/module-contract.md` of `propelmc/propel`: the options, the
exit codes, what goes to stdout, the words, the hints. **Look there before you add an option, an error or a
message.** CI runs its `scripts/check-module.sh` on the release archive.

A user's project knows nothing of Propel Dev, and builds without it: only the workflow and the `AGENTS.md`
that `new` writes name Propel, to try the plugin. Never have a build, a template or a message ask for a
Gradle plugin of ours.

## Build & test

```bash
./gradlew test detekt ktfmtCheck :cli:shadowJar   # the gate: run it before calling anything done
./gradlew ktfmtFormat                             # formats Kotlin and the build scripts
./gradlew :cli:test --tests "*.RecipeSynthesizerTest"
./gradlew :cli:liveTest [-PlivePaper=1.21.11] [-PliveEgress=nat]  # a whole session on a real, running Propel
(cd compare && npm install && node compare.mjs)   # one plugin in a plain server, in dev and in a box: what differs
./propel-dev --help                               # runs the CLI jar built by :cli:shadowJar
./gradlew :cli:bundleArchive                      # build/dist: the release archive, with its own Java
scripts/smoke-bundle.sh cli/build/dist/*.tar.gz   # runs that archive with no Java on the PATH
scripts/privacy-check.sh                          # what CI's privacy job checks (also --commits A..B)
```

The build runs on Java 21 or later; a missing Java 21 toolchain is downloaded (foojay). detekt is strict in every module: fix a finding, do not
suppress it, unless the rule is wrong for the case and a comment says why.

## Architecture

Four modules, all under `dev.propelmc`. Versions live in `gradle/libs.versions.toml`, shared build
logic in `buildSrc/`.

- **`cli`** — the program (Kotlin, Clikt). Carries the companion and the agent as `.bin` resources,
  because Shadow unpacks every `.jar` it finds.
  - `config/`: `PropelToml` and its strict reader and writer, and `RecipeSynthesizer`, which turns
    a project's recipe into the one the base snapshot is built from, or into layers. **Mirrors Propel's
    `docs/recipe.md` and `recipe.rs`**: a new recipe field there needs one here, in the model, the
    reader, the writer and, if it has rules, `PropelTomlRules`. `RecipeKeysTest` tells which are missing:
    the gate goes by recorded answers of Propel's, and `:cli:liveTest` asks the one that runs, so run it
    with each new Propel. What only says something here (`[dev]`,
    `if_missing`) stays here, as an older Propel refuses it (up to 0.3.1 and 0.2.0): `SnapshotOrder` leaves
    it out, and Box has to do so, too. `PluginJar`, `PluginGraph`
    and `PluginClassifier` read from the plugins' jars which of them have to wait for their data and
    when they start, `PluginStart` whether the
    server has to start twice for them, and `Layering` whether it can do without them at first.
    `SnapshotTuning` is what the recipe leaves open and Propel's own default doesn't suit. A default that a
    plugin can feel is otherwise Propel's, and one that isn't is told in every session (`serverLine`).
  - `gradle/`: `GradleBridge` runs the user's build through the Gradle Tooling API, with
    `propel-dev.init.gradle` as an init script. That one adds the tasks `propelMetadata` and
    `propelMetadataFast` to the project, which write `build/propel/metadata.json`: where the build puts
    what, which libraries go with it, also those that only Shadow bundles, and which version of the
    server's API it compiles against, and nothing that a file says by itself. `ProjectMetadata` knows what the plugin's descriptor has
    to say, and adds the name for Propel's other tools, which read that file: **its place, `jarPath`,
    `pluginName` and `version` are in Propel's module contract.** The script is Groovy, takes Gradle 7.3 and
    the configuration cache, and is code that no compiler checks: `InitScriptTest` runs it in real builds.
    `BuildErrors` makes the lines for the terminal of what Gradle says, all of which is in
    `.propel/build.log`. `GradleBridge`'s `siblings` are the other projects of the build whose tasks ran,
    from Gradle's progress events and one look at the build's settings per connection, and for their
    scripts alone those above them. After a build that got to no task, they are all projects, as the
    script to put right may be any of theirs. `BuildJdk`
    picks the JDK that Gradle runs on: the bundled runtime is no JDK, so `JAVA_HOME`, `java` on the
    `PATH` or macOS's `java_home`.
  - `instant/`: decides whether a rebuild can be patched into the running server.
  - `ipc/`: the client side of the companion's socket. `Framing` is how files cross it.
  - `propel/`: the client for Propel's HTTP API, over TCP or a Unix socket. `PropelConnection` runs
    `<engine> connect --json` (which wakes the runtime) once a session, and again only when the
    endpoint refuses or the token is refused; `PROPEL_HOST` (with `PROPEL_API_TOKEN`) skips it.
    `PropelEnvironment` is what the front door hands over. `PropelClient` has one function per
    endpoint. `Features` is what the runtime offers: without a required one nothing starts (`propel
    update`), without another the plan does without, never trying a route to read its refusal. **Mirrors `docs/api-v1.md` of the runtime (`propelmc/engine`).**
  - `session/`: the dev loop. `PropelDevSession` collects what happens (saves, keys, a server that
    is gone) and has `ReloadLoop` deal with it, round by round, on one thread. Each round compiles
    once. `EarlyStart` is the first round's server, started while Gradle still compiles.
    `BackgroundLayerWarmer` has layer 0 made for a session that began without it. `Planner` works
    out the mode and the server a build needs, `ServerHost` is Propel's side (one server at a time,
    by a name that only this project uses and that ends with its directory's), `ServerConnections` connects
    to that one's log and companion, `StateKeeper` fetches the state from the old server and
    makes it ready for the next, `Deployer` brings state and plugin into that one. `PluginNotices`
    says whose data the next server will not have, once per session whose is lost, and who cannot run. `BuildNotices` says what a build that
    worked still leaves open: a guessed Paper version, a library that Gradle did not find. `ServerNews`
    says where to play and on what (`serverLine`), whenever that is not as it was.
    `ServerPorts` is where the server is on this machine: Propel picks the numbers that it forwards to,
    so `--port` and each of the recipe's `network.ports` have a `PortRelay` that outlives the servers.
    `SessionRecord` (`.propel/session.json`) tells other processes, such as `propel dev exec`, which server
    has the plugin, whether a round is under way and why the last one failed (`Problems`).
    `UnsavedServer` (`.propel/unsaved.json`) names the server whose world is newer than the one here, for the
    next session: one that was killed has left that server behind, and `LastSession` goes on with it.
    It must be gone before a server that does not have the whole state yet can go by the same name.
    `LookRequests` has the session look for changes first, once for all who wait, and `SessionRequest`
    is what else it can be asked for: a file in `.propel/`, and then a look. `RunningSession` is that side
    of all three, and `RunningServer` what `exec` adds to it. `SessionLog` (`.propel/session.log`) has all
    that a session prints. `SessionIndex` lists the projects with a session in `dev-cache/sessions`, for
    `propel status`. `BackgroundSession` starts one as a program of its own, for `--detach`, and
    `SessionOptions` tells whether the one that runs already will do.
  - `server/`: `BaseSnapshots` comes to the snapshot every server of a session starts from:
    `LayeredSnapshotPreparer` makes it in layers, `BaseSnapshotPreparer` as a whole.
    `LayerZero` is the one place that asks for layer 0, looks for it and remembers it, and
    `LayerZeroWarmer` does so for a recipe whose plugin nobody has built.
    `RemoteJars` has Propel find
    and hand over the jars that a recipe names by where they are published. `DevCache` keeps them,
    and what is worth knowing again in the next session, in `dev-cache` of `propel`'s directory
    (`PropelEnvironment.home`).
  - `sync/`: `StateSync` carries the dev world, its players, the operators and the data of the
    plugin and of those that start with it into a new server and back out of the old one. `SyncPaths` is
    the only way from a received name to a file.
  - `world/`: the dev world on the developer's disk, and the seed it started from. `StoreLayout`
    knows what is where in it.
  - `watch/`: `WatchRoots` is what a session watches, of the project, its siblings, the jars that the
    build takes from the project itself, and the server. `FileWatcher` polls it, or looks at once for
    whoever cannot wait (`lookNow`). A sibling or such a jar is only known once a build has used it, so
    what is older than the beginning of that build is no change.
  - `ui/`, `commands/`: terminal output, the Clikt commands. `DevCommand` is the root (`propel dev`),
    with `new`, `init`, `clean`, `exec`, `warm` and `help` below it, and `status`, `reload`, `stop` and `logs`
    (`SessionCommands`) for the session that runs, wherever it was started. All of them are a `PropelCommand`, which
    has the options that every module takes and ends a command that comes to nothing: whoever cannot go
    on throws a `CommandFailed` with one of Propel's error codes, and `ExitCodes` has the exit code for each.
    `failureOf` is how an error of Propel's gets there, by its class and error code alone, never its words.
    `ExecCommand` **mirrors `propel box exec`**: its JSON is the same, but for `--allow-old`, and so is
    how it knows that a command threw (`ThrownByCommand`): by the stack trace and the command, not by any
    server's words.
- **`gradle-plugin`** — `id("dev.propelmc")`, which generates `plugin.yml` from a `propel { }` block. Nothing
  here needs it, and no new project has it.
- **`companion-plugin`** — the Bukkit plugin in the base snapshot. Loads the developer's plugin once
  per server, between the plugins it builds on and those that build on it (`Dependencies`), patches
  method bodies, reloads the dev world, shows the build's state in the game. `PluginInstaller` takes
  plugins into a server that has started, and `LatePlugins` loads them. `InstalledPlugins` and
  `PluginGraph` tell who waits, where the CLI could not, and `UnkeptData` whose data nobody keeps, and whose changes get lost. `MdsClient` reads the session's metadata,
  `DeployLoginLatch` holds logins until the deploy is complete, and `ConnectionHold` the connection itself, before
  its first byte is read, so that ViaVersion gets into it although it starts later. `WorldSyncHandler` is the server's
  end of `StateSync`, and `WorldLayout` knows where a Paper version keeps its worlds and players.
  `LevelDat` writes the `level.dat` that Paper since 26 has for its first world alone.
  It is built for Java 17: Papers before 1.20.5 log an error for each class that is newer.
  `DevWorldRouter` sends players to the dev world instead of the void one, and `OtherDimensions`
  swaps the nether and the end.
- **`agent`** — a Java agent without dependencies that records the CRC32 of the bytes each class was
  defined from, which is what a patch is verified against. In a snapshot that knows no project it
  records nothing (`RECORD_LATER`) until the companion says which packages.

### How a change reaches the server

1. **Patch:** only method bodies changed, so `InstantLane` replaces them in the running server. Not if
   nothing would run one again: `CallGraph` finds what only `onEnable()`, a constructor or a static initializer
   that has run leads to. New code that looks tested but never ran is worse than a second of waiting, so who
   runs a lambda once is listed in `RunsOnce`, with a case in `RunOnceTest` for each. What calls something
   again has its cases in `RunsAgainTest`.
2. **Swap:** the state is pulled, the same snapshot restored in the old server's place (its players
   are handed over), and state and plugin pushed into it. Also when `propel.toml` or a file it names
   changed, if the snapshot turns out to be the same.
3. **Replace:** a server from another snapshot, when something in that has changed. The old one runs
   until the new snapshot is there, or stops first when Propel has no room for both. The new one takes
   its place as in a swap, by a reset that names the snapshot (`ServerHost.takePlace`). If Propel
   refuses that or the new one does not come up, the session goes on with the server that the snapshot
   was made in, or with another one from it. Then the players have to join again, and one line says so
   and why. A runtime without `instances.reset_snapshot` always takes that way, and nothing is said.

A change to a library on the runtime classpath, a sibling project's output included, is never patched.
A build can also make a file that `propel.toml` names, such as the jar of a sibling plugin. The round of
that build takes it to the server (`ProjectRecipe.built`), and what the watcher says of it later is no
news. If such a file outside `build/` changed while Gradle ran, nobody can tell whether the build saw it, so
Gradle runs once more. Never a third time, as it may be a task that writes there each time.
A snapshot that Propel no longer takes (expired, removed, from before an update) is made again in
the same round.

### The layers

In dynamic mode the snapshot is made in two layers:

- **Layer 0** is Paper with the companion as it is and the agent, and nothing of the project but how
  the recipe describes the server: its properties, JVM, VM and network, the files outside `plugins/`,
  and what `propel.lock` pins of it (`lockOfServer`). Every project with the same of these asks for the
  same, to the letter. It is the one time that Paper starts, and that Propel's `warmup_join` is paid:
  every server from here on has what the first player needs. While that player joins, the companion
  has the server set up its support for materials from before 1.13 (`LegacyMaterials`), and the player
  leaves when that is done. The first plugin that wants one would otherwise wait for it in each reload.
  Its id is in `SnapshotIdCache`, so a session that finds it there asks Propel only whether it still
  has it. It has one more start where a plugin downloads (see below).
- **Layer 1** is a server from layer 0 in which the companion has loaded the plugins that don't wait,
  with their files (`installPlugins`), as a checkpoint. Its name, `dev-l1-<hash>`, says all that is in
  it, so whoever knows layer 0 can ask for it by name. Without such plugins and files there is none,
  and layer 0 is the snapshot. The server it was made in goes on as the session's first. With a later
  change another one from the snapshot takes the old one's place, and it ends with the round.

What waits, what the recipe copies into the data of those plugins or of the project's own (or the state's
copy in its place, with `if_missing`), and the project's plugin are in neither. `Deployer` brings them to
each server, so a change of any of them is a swap. `BaseSnapshot.toInstall` says who they are. A server gets them only once the one before it is
gone, so that all of them can be used is checked as the snapshot is prepared.

`LayerPlanner` refuses what would not come to the same server:

- a `[snapshot]` with `warmup`, `ready`, `settle`, `prep`, `bake = true` or `layers = false`;
- a server jar of the project's own, and JVM arguments that name a file in `plugins/`;
- whatever takes a first start with all of the project's plugins (see below), and files in
  `plugins/update/`;
- beside plugins that don't wait, a `permissions.yml` or `help.yml`, which Paper reads after them;
- a plugin that only a starting server can load.

The companion loads a plugin that has a `paper-plugin.yml` by the `plugin.yml` beside it, from a copy
without the former, unless it has a `bootstrapper` or a `loader` (`BOOT_ONLY`, in both modules) or a
`plugin.yml` that Bukkit would not take for the same plugin, or that asks for more: `libraries`, another `load`, or a
`depend` that Paper would not insist on (`forBukkit`). The copy's manifest says that it has Mojang's names
where it says nothing: Paper knows that of its own plugins, but would translate one of Bukkit's. Those with
`load: STARTUP` hear of the worlds before the others are enabled, as when Paper starts.

**Plugins that download** what they need as they start get it in layer 0 (`PluginStart.Twice.downloading`),
as only Propel's bake has a network. It starts with them, whoever they `depend` on and the recipe's files for
them, which may say what they need, and with nothing else of the project's: a jar that somebody builds must
not have Paper started again with each change. As that start ends, the companion takes them out by the
`downloading.json` list (`Dependencies.removeDownloading`). The next one is that of a bare server where what
they made is in `plugins/<name>` and `libraries`, and they are loaded late like any other.

- The key is all that goes in, by content: their jars, those files and the list. So a new version makes
  another layer 0, and whoever gets one has put the very same into it. Neither the dev world nor the state of
  a session is ever in it.
- If one of them does not run as that start ends, the companion ends Paper with an exit code of 1. Then Propel
  keeps no snapshot, and `LayerZero.build` throws a `LayerException` that holds for the session only. The companion
  names whom it was about in Paper's log, the end of which comes with Propel's error. Without
  such a line it was something else, and Propel's message says what.
- Whoever cannot start without the project's plugin, or without a file of the project that does not
  download, still has the server built as a whole.
- Layer 0 has the recipe's files for them, unlike those of any other plugin, so nobody sends them again
  (`BaseSnapshot.downloaded`). A push replaces a plugin's whole directory, and what it downloaded with it.
- When there is state for one, the push does come. It keeps what only the server has
  (`WorldSyncHandler.keepDownloads`): the state may be from a version that needed other files. Settings and
  databases are not kept so: a new version takes over the old ones only if it finds no new ones.
- `propel dev warm` makes the bare layer 0 all the same, as only the project's build tells who needs its plugin.
  It says that the session makes another one, if a jar tells of a download or is not here to tell.

What fails at runtime (a plugin that does not enable late, a Propel without checkpoints) throws a
`LayerException`. In either case the server is **built as a whole**, the user is told why after each such
build, and what ends it if there is a way, and the session does not try the same layer 1 again. Nor does the
next one if the plugins are to blame (`LayerProblemCache`), unless `--refresh` asks for it. If they are not,
the next one is free to try, but has what was built instead to start from, as below.

Layer 1 is made beside the running server, under the second of a project's two names
(`ServerHost.names`). The one that it was made in is the session's from there if no other can take the old
one's place. Without room for both, the old one stops first.
Its first token is in the snapshot's memory, so it is good for that one server: the successor gets
the session's with its metadata.

**When neither layer is there** and the project has a layer 1 (`LayerPolicy.ON_WARM`), the first server of a
session is built as a whole, which takes one server and one snapshot of it, and not two of each.
`BaseSnapshot.toWarm` then has the layer 0 that was missing, and `BackgroundLayerWarmer` has it made in the
quiet between two rounds, once a server runs whose deploy succeeded. A later snapshot of the session is for a
change (`Builder.isForChange`), and more of them may follow. So it is made in layers whether layer 0 is there
or not: otherwise changes in short order would each break layer 0 off and have the server built as a whole.

A server that was built as a whole serves until something in it changes, and only then is layer 1 made.
`BaseSnapshots.known` has the order in which `prepare` and the early server look for a snapshot, and both
go by it:

1. layer 1, if it is there;
2. the server that was built as a whole, if it is still there and nothing in it has changed. Then
   `toWarm` is set only if layer 0 is not there, as after a session that ended before it was made;
3. neither: layer 1 is made on layer 0. Without one, both are for a change, and otherwise the server is
   built as a whole. What leads here is that there was no whole, as on a layer 0 that somebody else had
   made, that it expired, or that something in it has changed: the recipe or `propel.lock`, a plugin or
   file, also of those that wait, or of the project's own plugin the packages and what its descriptor says
   of others.

`LayerPolicy.ALWAYS` leaves the second out. So does a project without a layer 1, whose snapshot is layer 0.

Layer 0 is in nobody's way while it is made:

- It never prints, and what goes wrong with it is dropped and not tried again in the session.
- Before the session has a snapshot made or a new server started, and as it ends, it is interrupted and
  waited for. That ends its connection, and with it Propel's build. Only what was broken off so is tried
  again, once it is quiet. Patches and resets go on beside it.
- A layer 1 that is to be made on that very layer 0 waits until it is done instead (`Builder.makeWay`), and
  the user sees its steps.
- Propel takes a moment to have the room of a broken-off build back, and tells nobody who waits for it.
  So what comes next is asked for again until there is room (`onceThereIsRoom`), before an old server
  would have to stop for it. A reset that finds no room beside it goes on as a new server.
- It makes layer 0 alone. Layer 1 takes a server, and only the session starts those.

`propel dev warm`, and `--warm` of `dev new` and `dev init` (all three `WarmUp`), make the same layer 0
ahead of time. `RecipeSynthesizer.layerZero` needs nothing but the recipe for it, so it is the very one
that a session asks for later. Whether the plugins have something against layers is not known by then:
`LayerPlanner.problemOf` says only what the recipe tells by itself. Without a `propel.toml`, all go by
`StarterRecipe.versionOf`.

### The plugins that wait

A plugin reads its data as it is loaded, some in `onLoad` already, so one that the snapshot runs
could not be given any. In dynamic mode, the plugins whose data is kept are therefore not in the snapshot:

- those that the project's builds on: its `depend` and `softdepend`, those that name it in their
  `loadbefore`, and what all of these build on;
- those that build on the project's plugin, or on one of the former;
- those that `keep_data` under `[dev]` names, with what they build on and who builds on them. It adds
  somebody only where nobody else does (`PluginGraph.added`), so that whoever builds on the project's plugin
  still starts after it. `Planner` puts it into the `ProjectMetadata`, and so all that goes by the
  descriptor goes by it, too, from the next server on.

Their jars wait in `.propel-dev/waiting/`, and in a restored server `Dependencies` loads them from there,
after their files have come. `LateStart` is when they are enabled: those with `load: STARTUP` before the
dev world is loaded, those that build on the project's plugin after it, and all others right before it, as
Paper would.

All of them are loaded before that. Paper constructs every plugin first, and only then calls each one's
`onLoad`. Many hand themselves to another in their constructor, which takes nobody any more after its own
`onLoad`. So `LatePlugins.load` gives Paper's own plugin manager all jars at once, or, before 1.20.5, a
directory with links to them. Never load them one by one. They are enabled in the order that Paper has
loaded them in. There are two such batches:

1. those that the project's plugin builds on, before the dev world;
2. those that build on it, after its constructor and its `onLoad`. `InnerPluginHost` calls that one, as
   Paper has not constructed the plugin, and tells Paper's dependency tree and class loaders of it
   (`ReflectionProbe`): a plugin whose `depend` Paper does not know would be broken to it.

Paper's own start is one batch with all of them in it, so some of it is still another way here:

- The project's plugin is constructed after the `onLoad` of the first batch, and is past its own when the
  second is constructed. So a plugin that hands itself to the project's in its constructor fails, as
  ViaBackwards does beside ViaVersion's own build. Only `--mode native` has that.
- Those with `load: STARTUP` are enabled before the `onLoad` of the project's plugin.
- Before 1.20.5, their `getFile()` is the link in `/tmp`, and not `plugins/<name>.jar`.
- An alias in the server's `commands.yml` for one of their commands is not there.
- `LifecycleEvents.COMMANDS` comes with the cause `RELOAD`, and there is no `RegionizedServerInitEvent`.

Whoever does not run in the end is in the report of the load (`Dependencies.notRunning`), but for the spark
that newer Papers pass over for their own (`BundledSpark`). The session names them for every server, as
nobody would look for them in the log next to `✓ … loaded`, and `LoggedErrors` finds the reason there, from
the server's first line on: a plugin of the snapshot failed before the part that the session shows. One
that turns itself off is named once.

Natively the plugin was there from the first line on. `StartLog` leaves out of the server's start only the
`INFO` lines that aren't about the plugin, and a short list of what every server warns of. In doubt a line
is shown: few errors of a plugin have its name in them, such as those of a class's own logger. It waits for
whether the plugin runs, as all of the start is shown if it doesn't.

`LoopbackPorts` looks up in the kernel's lists what the server listens on for itself alone. The report of the
load has it, as a forwarded port would look fine and answer nobody. A plugin that opens its port only later
is not found out.

What the companion does for the CLI on the main thread can take longer than Paper's watchdog waits for a
server. `Watchdog` has it look away for as long, but for no more than 45 s: after that its thread dump
says in the log what hangs, before the session gives up at 60 s.

Not among them, and so in the snapshot with data that starts over with every server, are

- plugins that have nothing to do with the project's. Each one that waits makes every reload longer.
  `UnkeptData` finds out at a pull which of them have files that are newer than the deploy, and the
  session names them with the way out: `keep_data`. What one writes as it is disabled comes
  too late for that;
- plugins that only a starting server can load, and what these need. A Paper plugin is loaded as Bukkit's
  where its `plugin.yml` comes to the same (`forBukkit`). One of them that cannot do without the project's
  plugin does not run at all, nor does whoever needs that one, which the session says.

The jars that wait get there in one of three ways:

- **The session sends them** to each server, where the snapshot is made in layers.
- **The server starts once** with them waiting, where the snapshot is built as a whole and the jars
  tell everything. `PluginClassifier` splits them, `[[files]]` puts those that wait into the directory,
  with their names and order in `plugins.json`, and `snapshot.bake = false` keeps Propel from starting
  the server a second time.
- **The server starts twice**, where they don't. As the first start ends, the companion moves the
  jars there from `plugins/`. What it goes by is `project.json` in that directory, the project's plugin as
  the others see it, and `snapshot.bake = true` is for Propel, which otherwise starts a server with network
  access only once. This is for
  - a jar that cannot be read, two plugins of one name, or a `plugins/*.jar` from `[[files]]` or
    `seed_files`;
  - published plugins, when the daemon cannot resolve them;
  - any plugin that downloads its libraries as it starts, unless the servers have `egress = "nat"`:
    only Propel's bake has a network. In layers that start is layer 0's. `StartupDownloads` finds those by the addresses in their classes,
    which is a guess. `bake = false` in the recipe overrules it. What a plugin comes up without, such
    as Minecraft's client for BKCommonLib, is no reason: whoever wants it says `bake = true`;
  - a waiting plugin without Mojang's names on Paper 1.20.5 to 1.21.x, which would translate it again
    in every restored server;
  - `bake = true` in the recipe.

A server with neither file is a native one, where everybody's data is there from the start and is kept.

`PluginClassifier` must come to what `Dependencies` would. `PluginGraph` is the same in both, and the
companion's `JarDescriptor` makes of a jar what the CLI's `PluginDescriptor` does: change both.
`PluginGraphMirrorTest` and `JarDescriptorTest` run the one against the other.

In all three ways the snapshot's server runs without the plugins that wait, or that never start. Where there
is one, `ready` and the warmups' `expect`, which may wait for what it says, are dropped.

The companion tells the CLI their names in its `welcome`. In layers the CLI has sent them, and the answer
to that (`pluginsInstalled`) has the names.

In **native** mode the plugin, the world and all plugins' data are built into every snapshot,
since Paper cannot load them late. Such a snapshot is removed with its server. Its state is in
`.propel/native`, apart from dynamic mode's in `.propel/dev-world`: it is the server's whole level.
The companion does not run on Folia or Fabric: such a server gets the plugin alone, and no state is
kept.

**In both modes the world that is kept is a level like any other server's**, which Propel Box or
`[world] path` takes as it is. The server has the dev world as a second one, and so in other places:
the nether and the end are worlds beside it, its players are with the first one, and since 26 it has no
`level.dat`. So what the two sides send has logical paths (`SyncPaths`), and each side has its own
table of where those are, `WorldLayout` in the companion and `StoreLayout` in the CLI. The
`level.dat` is made up at each pull, from the server's own, what the last one had and the world's
settings. Paper has more of a world in files of each dimension than Minecraft itself, which has them for
the whole level. A level from elsewhere gets those before it is used: `StoreLayout.shareLevelData` copies
the seed and the game rules, and the companion's `LevelDat` writes the spawn, the difficulty and the age.

**What else is in the server's directory is the project's if the snapshot had nothing of that name**
(`ServerFiles`, `server/<entry>` between the two sides, `@server/` in the store). Nobody can tell which plugin
made a file, but one that was there before the first push is from the recipe or from a plugin that runs in the
snapshot, which has read it by now. If such a one changes, the session says that this is lost. Four files are
in every snapshot and yet go along: the whitelist, the bans and the names of who was here, which `PlayerLists`
has the running server read again. A new kind of Paper may make a file of its own there: natively it would be
kept, so it goes into `SERVERS_OWN`. The worlds that plugins make are such entries up to 1.21, and
`dimensions/<namespace>/<key>` from 26 on. What a server has no place for, as one of its own files or worlds
goes by that name or it is of the other layout, it leaves to the CLI, which keeps it for one that has.

**A copy of a running server is in its memory** (`RunningCopies`, `SteadyCopy`), as the whole disk of the VM is. So
the copies of a root may only take a quarter of what is free, a failed attempt is gone before the next, and a root
that changes all the time or is too large waits for the reload.

What the level itself keeps in `data/` (scoreboards, boss bars, command storage, maps, raids) starts over with a
swap in dynamic mode. The server reads those files once, as it starts, and writes them from memory
from then on; files put there later would be ignored and overwritten. For the same reason
`getWorlds()[0]` is the snapshot's empty world there, not the dev world.

**A server that is saved from is stopped, as far as anybody in it can tell** (`ServerStop`), in the order of
Paper's own `stopServer`: `isStopping()` is true while the plugins are disabled, players close what they have open
and drop what is on their cursor, then all is saved, and then the plugins' shutdown hooks run. Only the players
stay, as Propel sends them on with a command of this very server.

**What is saved has to be on the disk when the save returns**: the CLI fetches the files right after it.
Only `WorldSaver` saves worlds. Paper has had a way to do that with one world since 1.21.4 (`save(true)`; the
plain `save()` does not wait). Before, `save-all flush` does it with all of them, also with `save-off`.

### The early server

When a session begins, `build/propel/metadata.json` still has what the last build said. If it says the
same again, its server can start while Gradle compiles. Never natively, where the server takes the new
jar. `Planner.foresee` makes the plan for it,
`BaseSnapshots.remembered` works out the request for its snapshot without Propel, and `SnapshotIdCache`
knows the id that Propel gave it, or that of the layer 0 which the name of layer 1 builds on. There may
be two, layer 1 and the server built as a whole, and it starts from the first that Propel still has. Once
Gradle is done, the round takes the server over if the plan and every file in the snapshot are still the
same, and ends it otherwise. What each server is sent after its start may have changed meanwhile.
After a cold start it is a server from the one built as a whole, whether layer 0 was made or not, and
from layer 1 once there is one.

It is a guess, so Propel is only asked which of these snapshots and of their layer 0 it still has. Nothing is built,
resolved or looked up for it, and nobody hears of one that came to nothing. Whoever takes a shortcut
here has to keep that: a newer Paper, for one, goes unnoticed until the snapshot expires.

### Switches in the environment

The README has them for the user, under "Switches for trouble".

| Variable | |
|---|---|
| `PROPEL_DEV_PARALLEL_START=0` | no early server |
| `PROPEL_DEV_LAYERED=0` | the snapshot is built as a whole, as with `--no-layers`, and there is nothing to warm |
| `PROPEL_DEV_SMART_COLD=0` | both layers are made at once when neither is there, not the server as a whole first, and one that was built so is not used. So it is with `--refresh` |
| `PROPEL_DEV_MEMORY_MIB=N` | the server's memory in dynamic mode, where the recipe has neither `vm.memory_mib` nor `java.heap` (1536) |
| `PROPEL_DEV_WARMUP_WORLD=1` | load a world before the snapshot |

## Invariants

- **The project's `propel.toml` is never changed by a session.** `RecipeSynthesizer` is pure and
  returns a new recipe.
- **What Propel would refuse, the reader refuses**, with every problem listed. No key is ignored
  and no default is made up: an absent field stays null.
- **The EULA is never accepted on the user's behalf**, not even by pressing Enter. Nor is a server
  warmed without it: `propel dev warm` takes `eula = true` in the recipe or `--eula` on that very
  command line, and `--warm` also a yes at the command's own prompt. What `propel dev` remembers of a
  project without a recipe (`EulaRecord`) is good for its sessions alone. `propel dev --eula` holds for
  that session, and changes no `propel.toml`.
- **A patch is applied only when both sides agree on what is running.** When in doubt, escalate
  with a named reason: a needless swap is cheap, stale code is not.
- **Every server and every snapshot says that it is Propel Dev's**, by `owner` and by a name that begins with
  `dev-`. `propel status` and `propel prune` go by that. A runtime that does not know `owner` refuses it, so
  it is only sent where `Features` has it.
- **`propel dev exec` runs on what was last saved, or fails and says why.** No pause makes that
  certain. It asks the session to look at the files, and whatever that finds is in the record as work
  to do before the answer goes out. After each round it asks again. So whoever puts something into the
  session's `events` writes the record under the same lock, and a round that ends without the newest
  code on a server says so through `Problems`, not to the terminal alone. `status --wait` and `reload` keep
  to the same. What made a round fail has to
  make the next one fail too, for as long as it is there (`ProjectRecipe.mustReload`). A file that can
  change the plugin is watched, or named in the README as one that is not.
- **Only who may write to the project has its session do something.** The loopback port is open to every user
  of the machine and to any page in a browser, so all that a connection to it brings about is a look at the
  files. A new request needs its file in `SessionRequest`, never a word on the port.
- **`propel dev --detach` leaves a session that is ready, or none,** or with `timeout` one that will be either.
  Whoever is told that it failed has nothing to stop. The session in the background ends by itself when its
  first round comes to nothing, and its error and exit code are the command's. Whoever asks later finds the
  reason in the record that it leaves (`start_problem`). Of several at once, one starts the session and the
  others wait for it: they never end one that they did not start, and each is told whether it did
  (`started`), so that no script ends the session that somebody has open in a terminal.
- **A request to a session is done or refused, never taken for another one.** `ask` has made sure that the
  session took its file. A round deals with all that came at once, and the one that takes the most away wins.
- **A request counts for as long as somebody waits for it, and for nothing later.** `reload --fresh-world`
  deletes a world. So its program holds a lock on the request's file, which the system lets go of however the
  program ends. The session asks for that when it takes the file and once more when the world is about to go:
  after everything that takes long, and right before the old server does (`StateKeeper.startOver`). So
  natively, the snapshot is made as if the world were gone (`Plan.without`), and is made again if nobody waits
  any more. No clock tells it, as that may jump, and a session may be suspended for hours. By the time that a
  session is at rest, whoever asked has the answer: what did not start over by then is kept, and said to be
  (`kept`). That holds for the keys and for `propel dev --fresh-world` as well.
- **Of a world only what is certain is said.** A session whose world is saved deletes its record as it ends,
  and nothing else ever does: who cannot write to it empties it, and so does `--detach` before it starts the
  next one. So `stop` says "saved" only without the file, and "not known" for all that it cannot read there.
  What was started over is said to be gone (`started_over`), also when the round fails after that.
- **One load per server**, of the plugin and of each that waits for it. There is no unload, and there
  must not be one.
- **What the JVM holds in the snapshot is the same in every server restored from it.** Think of this
  for anything that a server only sets up as it starts. Only the random generators are renewed, by
  Propel, with each restore (its `guest/renew`). With a Propel that doesn't, new entities get the ids
  of ones in the carried world, and Paper crashes over that. `:cli:liveTest` checks it.
- **A pull disables those that build on the plugin, then the plugin, then those it builds on**, so that
  `onDisable` writes what they have in memory. A server that was pulled from is only good for being replaced.
  A copy of a running server (`RunningCopier`, `RunningCopies`) is the exception: once a minute it takes what is
  on the disk, and stops, saves and says nothing. So a server that is lost costs what a normal one would.
- **Only a server whose deploy succeeded is ever pulled from.** One that failed halfway must not
  overwrite the state it was given. Nor does the data of another plugin that did not come up. A
  pull that fails keeps the old server; one that is never
  answered does not, since the fix for a plugin that blocks its server has to get through.
- **A file of the recipe's wins over the state's, or with `if_missing` gives way to it**, by one rule for
  both modes (`mergedWith`). In dynamic mode that is about the data of the plugins that start late: all else
  is in the snapshot by then, and wins (`overruled`), but for the kept operators. `SnapshotOrder`
  leaves the key out of what Propel gets: up to 0.2.0 it refuses it, and a snapshot is the same with and
  without it.
- **A world is thrown away only for one that can take its place.** The seed is checked before a server
  stops or a file goes, and a server whose successor never came is saved from again.
- **A session leaves nothing behind.** However it ends, its server is killed, by name when its id
  was never learned, and so is an early one that nobody took over, even while its start is under
  way, and one that layer 1 was made in. These go by either of the project's two names, and one that
  does not go keeps no other one. A layer 0 that is being made is broken off. Two sessions in one
  project are refused (`SessionLock`), and so is `propel dev clean` beside one.
- **Only Propel knows where plugins are published.** The CLI asks it which jars a recipe means and for
  their bytes, and contacts nobody else. It does not ask for jars that are in the cache: a recipe names
  exact versions. Only `--refresh` does, once in a session.
- **The cache is never trusted.** `dev-cache` may be deleted, broken or out of date at any
  time, which costs a session time and nothing else. A jar from it is used only if its digest is right,
  and goes after a month if no request that is remembered came to it.
- **`warmup_join` is left to the recipe**, and so to Propel's default, which spares the first player
  the wait. In layers it is part of layer 0, and nobody waits for it again. If that player could not
  log in, Propel makes the snapshot all the same and says so in it (`warmup_join`: `reason`, `detail`),
  also in one taken from its server. A session says so once for each `detail`, for any snapshot it uses,
  and so does `propel dev warm`, in its own words: `problem` is written for users of `propel build`. With
  `--refresh`, one that is there without such a player is asked for again with `force`.
- **Layer 0 knows nothing of the project but its server.** What gets into it makes another one for each
  project, and has Paper start for each.
- **Nothing is in layer 1 that its name does not tell.** A jar that changes while it is sent makes none.
- **A session removes only snapshots that it had built for one server.** Any other may be the
  developer's or serve the next session, and none is removed while a server runs from it.
- **The modules share no code.** The message types in `cli/ipc` and in the companion, `Framing`,
  `SyncPaths`, `SyncBundle`, the port, the warmup command, the
  directory that plugins wait in and its two files, `PluginGraph` and `LateStart`, the places in the bundle of `installPlugins`, what makes a
  plugin need a starting server (`BOOT_ONLY`), the metadata's keys, the agent's path and its
  `RECORD_LATER` are mirrored; a comment at each names its counterpart. Change both, and raise
  `PROTOCOL_VERSION` in both when a message's shape changes: a snapshot keeps the companion it was
  built with.
- **The session token is in no snapshot, file or log.** The companion learns it from Propel's
  metadata service after each restore, and `ProtocolTee` records the handshake without it.
- **A name from the other side is never a path until `SyncPaths` has resolved it.** It refuses what
  is absolute, leads upwards or goes through a link, on both sides.
- **Nothing is put in place by halves.** A bundle is unpacked beside its target, checked to its end,
  and only then moved.

## Terminal output

Everything printed goes through `TerminalUI`, and to stderr. Only what a command was asked for goes to
stdout, by `data(…)`: the lines of `exec` and `logs`, the answer of `--doctor`. A session has a copy of each
line in its log (`copyTo`). Where there is no terminal, a line is printed as it comes, and nothing that
moves or is drawn again. Spacing comes from scopes, not from blank lines:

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
- `ui.hint(…)` is what can be done next where nothing is wrong. `-q` leaves it out. What to do about an
  error or a warning is a `status(…)` below it.
- Helpers deep down print through the typed functions directly and inherit the open block.
- `beginBlock`, `endBlock` and `discardBlock` are implementation details.
- Nothing is drawn once the JVM exits: JLine closes the terminal in a shutdown hook. So a session says its last
  words before that, also after a SIGTERM (`runSession`).

Questions go through `InteractivePrompts`, which cancels with `PromptCancelledException`. A command
must also end when there is no terminal: `isInteractive` says whether anybody can answer, by the terminal
alone, as no command with a question takes `--json`. Without an answer it fails with `invalid_argument` and
names the option that gives one.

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
- `FakePropelDaemon` is Propel's API over TCP or a Unix socket, answering with captured responses.
- `SessionTestBase` runs whole sessions against `FakePropelHost`, a Propel that remembers its
  snapshots and servers, each with a `FakeCompanion` in it that takes and gives files. `events` has
  what happened, in order, and `calls` every request. `published` are the plugins it can resolve,
  and `features` is what it offers (`likeGvisor()`: no checkpoints). `room` is for how many
  servers it has memory. No unit test may start a session with the
  default `SessionServices`, or warm with the default `WarmUp`: they reach the developer's own Propel,
  and share a cache. `testWarmUp` has another one.
- The tests, and the programs that they start, have `cli/build/test-home` for `PROPEL_HOME`, so that none
  writes into the developer's own.
- A program that a test starts has a temporary folder that goes with the tests (`commandOf`, or
  `cleanedUpAfter` for the real one), as one that is killed removes nothing. The companion's tests have
  one under `build/`, as its folder for plugins stays on purpose.
- A test that takes five minutes has failed, with the stack of where it stands. In `cli`, each runs in a
  thread of its own for that. The companion's can't, as MockBukkit takes any other thread for a wrong one.
- `PluginJarFixtures` writes plugin jars, down to classes that name an address.
- `SessionOfItsOwn` is a session in a real process, for `BackgroundSessionTest`. `commandOf` starts one such.
- `StateTransferLoopbackTest` runs the CLI's real client against the companion's real server. For it
  alone the companion's *tests* depend on `:cli`, and for `AgentAccessTest` on `:agent`.
- A test that needs a port takes `freePort()`: on macOS, binding port 0 on every address can yield
  one that another program holds on the loopback.
- `OtherPapersTest` looks up all that the companion calls in the APIs of older and newer Papers than the one
  it is compiled against. What one of them lacks fails only as it is called. So whoever calls it does without,
  and is in the test's list. A Paper of another shape goes into the list in `companion-plugin/build.gradle.kts`.
- MockBukkit stands in for Paper in the companion's tests. It does not show how a real server saves,
  unloads or remaps, so a change there also needs `:cli:liveTest`, on a Paper of each world layout
  (26.3 and 1.21.11). `LiveSessionTest` goes through the steps with a snapshot that is built as a whole,
  for which 26.3 starts the server once, and 1.21.11 twice. `LiveLayersTest` runs whole sessions in
  layers, one that comes to them from a cold start, and one that has to do without them. What MockBukkit does
  not implement skips a test instead of failing it.
- **A bug that a plugin shows here has to be the plugin's.** `compare/` finds out: its plugin `Witness` puts things
  into the server, its worlds and its players, and notes what it finds after a restart, in a plain Paper with its
  own `stop` and in `propel dev` and a box. What differs is a bug here, or is in `known.mjs` with the reason, and
  then in the README as well. Whatever a user finds to be different goes into `Things.java` first. Run it
  after a change to what is saved, to how a server stops, or to what a plugin meets as it starts. It takes Java 25, Node and
  a running Propel, and the jars of the checkout: build `:cli:shadowJar` first.
- A newer Paper goes into `Versions.PAPER` once `:cli:liveTest` passes on it, and a new project in Java and in
  Kotlin builds for it. The first in that list is what new projects get, and all examples name it.

## Packaging

A release of Propel Dev is a module of `propel`: one archive per target, holding `bin/propel-dev`
(`bin/propel-dev.cmd` on Windows), `lib/propel-dev.jar` and `runtime/`, a `jlink` image of the
modules in `cli/src/main/resources/runtime-modules.txt`, so it needs no Java of the user's. That
list is curated: what `jdeps --print-module-deps` on the shadow jar says, without `java.compiler`,
`java.desktop` and `java.sql`, which only code that never runs names (annotations, SnakeYAML's bean
introspection, Gson's SQL adapters), and with `jdk.charsets` and `jdk.crypto.ec`, which jdeps cannot
see as they are service providers. Never `jdk.compiler`: its absence is how `BuildJdk` tells that
the runtime is no JDK. `--doctor` checks the list too. `.github/workflows/release.yml` builds the four targets on a `v*` tag,
writes `module.json` and `SHA256SUMS` (`scripts/module-manifest.sh`), signs both with minisign and
drafts the GitHub release; `.github/WORKFLOWS.md` has the secrets.

## Conventions

- Kotlin with a Java 21 toolchain, formatted by ktfmt; the agent is Java.
- [Conventional Commits](https://www.conventionalcommits.org/): `feat`, `fix`, `perf`, `refactor`,
  `docs`, `test`, `chore`, `ci`, `build`.
  The subject, and so a PR's title, says literally what the commit changes: a verb first (add,
  remove, fix, rename, reduce), then the command, setting or part that changed, in at most 72
  characters. Someone who doesn't know the reason must still see what was done. The problem behind
  it, what users notice and what was measured go into the body. So not
  `fix(exec): run on what was last saved, or fail and say why`, but
  `fix(exec): wait for pending reloads and fail after a failed build`.
- No home directories, real names, email addresses or references to private notes in tracked files.
