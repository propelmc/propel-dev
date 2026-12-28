# Propel Dev

Live development of Minecraft plugins, on [Propel](https://github.com/propelmc/propel).

> **In development.**

```bash
propel dev             # start the dev server and reload on every save
propel dev new         # a new plugin project, in Java or Kotlin
propel dev init        # write a propel.toml for the plugin project that is here
propel dev clean       # delete the dev world and the data of the plugins in it
propel dev warm        # make the snapshot ahead of the first start
propel dev exec CMD    # run a console command on the running dev server

propel dev --detach    # the dev server without a terminal, for scripts and coding agents
propel dev status      # whether it has what was last saved, and where to join
propel dev reload      # build, and take a fresh server
propel dev logs -f     # what the session says, with the server's log
propel dev stop        # save the world and end the session
```

## Dev or Box?

[Propel Box](https://github.com/propelmc/propel-box) (`propel install box`) runs the same `propel.toml` on
servers that are thrown away.

|                         | `propel dev`                                  | `propel box`, `propel run`                     |
|-------------------------|-----------------------------------------------|------------------------------------------------|
| For                     | writing a plugin, with a reload on every save | checks that repeat, CI, a clean server to join |
| The plugin              | built by the session after each save          | the jar that your build made last              |
| `onEnable()` runs       | on each fresh server, once that is up         | once, while the server starts for its snapshot |
| `Bukkit.getWorlds()[0]` | an empty world; the dev world comes after it  | the world of `propel.toml`                     |
| Afterwards there is     | all of [what is kept](#what-is-kept)          | nothing, once the server is stopped            |

So a plugin can work in one and fail in the other. One that takes the first world for the one with the
players needs `--mode native` in `propel dev`, which starts the server with the plugin in it, as Box does.
In Box, all servers with the same jar go on from the same snapshot, so what `onEnable()` draws at random or
takes as the start time is the same in each of them. Try a plugin in both before you release it.

## A new project

`propel dev new shop` makes a plugin in Java (or with `--kotlin`) that builds without Propel. It has a
command (`/shop`, but `/stop-plugin` for a plugin `stop`, as the server has a `/stop` itself), a test with
MockBukkit, a `propel.toml`, and what tries it on a real server without you:

- `.github/workflows/test.yml` builds it on GitHub, starts it with `propel run` and looks for the answer of
  its command. In a folder of a larger repository there is none, as GitHub would never run it.
- `AGENTS.md` tells coding agents how to do the same.

The server only starts with `eula = true` in `propel.toml`, on GitHub too. `--no-ci` leaves these two out.
Without a name, `propel dev new` asks for everything. The server is the newest Paper that Propel Dev is
tested with; `--paper 1.21.11` is another one.

## The dev session

`propel dev` builds the plugin, starts a server with it and watches the project. A change inside
method bodies is patched into the running server. Any other change gets a fresh server, with the world,
the players and the plugin's data as they were, and the data of the plugins that start with it; whoever is
online is handed over and stays connected, and the address stays the same. That takes Minecraft 1.20.5 or
newer on both sides; the session says when somebody has to join again. A change to what only runs as the
plugin starts gets a fresh server, too, as the running one would never get to it: `onEnable()`, say, and the
methods that nothing else calls.

Some changes take another snapshot: those to the server itself, such as its version, its memory or the plugins
in the snapshot, the first change of a plugin that starts with yours, and in native mode all that cannot be
patched. The old server goes on while that is made, and whoever is online is handed over then. There are two
exceptions:

- With another Minecraft version, only players whose Minecraft can join that one stay connected.
- If the machine has no room for both servers, which the session says, everybody has to join again, and the
  address can be another one. With a `port` of your own (see below) it stays the same.

Any Gradle build of a plugin will do, from Gradle 7.3 on: it needs the `java` or Kotlin JVM plugin and a
`plugin.yml` or `paper-plugin.yml` in `src/main/resources`, but nothing of Propel's. So it builds just as
well where there is no Propel. A project with the `dev.propelmc` Gradle plugin goes on working. All that the
plugin still does is to generate `plugin.yml` from the `propel { }` block. If you write that file yourself,
take out both. Everything that Gradle said in the last build is in `.propel/build.log`.

Your plugin gets the libraries in Gradle's `runtimeClasspath`, and those that Shadow's `shadowJar` bundles
from any other configuration. Each keeps its own name: a `relocate` has no effect here. If a task of your
own puts libraries into a jar, name them as `implementation` or `runtimeOnly` as well, or your plugin will
not find them. In native mode the server gets the jar itself, from `shadowJar` or else from `jar`.

Code that uses Minecraft's own classes (`net.minecraft`) needs Paper 1.20.5 or newer. Before that, Paper
has other names for them than the ones that your code is compiled with, and Propel Dev does not translate.

| Key         | From elsewhere                    |                                                |
|-------------|-----------------------------------|------------------------------------------------|
| `s` + Enter | `propel dev reload`               | take a fresh server now                        |
| `d` + Enter | `propel dev reload --fresh-data`  | new data for the plugins that start with yours |
| `r` + Enter | `propel dev reload --fresh-world` | delete the dev world, and start it and all data over |
| Ctrl-C      | `propel dev stop`                 | save the world, stop the server and end with 0 |

If the world cannot be saved, Ctrl-C ends with 130. `kill` (SIGTERM) saves the world and stops the server
in the same way, with the exit code 143.

| Option            |                                                                          |
|-------------------|--------------------------------------------------------------------------|
| `--detach`        | run in the background, and return once the server is ready (see below)   |
| `--port N`        | the port to join on; Propel picks one otherwise, for each server         |
| `--fresh-world`   | start the dev world and all data over first                              |
| `--no-instant`    | never patch, always take a fresh server                                  |
| `--no-layers`     | make the snapshot in one piece, not in layers (see below)                |
| `--refresh`       | take Paper's newest build into `propel.toml`, get published plugins again whose file was replaced, and retry a test player who could not join |
| `--mode native`   | load the plugin as the server starts; chosen by itself where it has to be |
| `--debounce DUR`  | how long the files have to be quiet before a build (`300ms`)             |
| `--eula`          | accept the Minecraft EULA, without a question                            |

`propel.toml` can have the port and the mode, so that nobody has to type them each time:

```toml
[dev]
port = 25580
mode = "native"
```

An option wins over the file, also `--mode auto`. If something else has the port, such as a session in another
checkout of the project, Propel picks one; only with `--port` does the session fail. A session goes by the port
and the mode that the table has as it starts, and tells you when they change. The table is for `propel dev`
alone: the server doesn't know it, and `propel box` leaves it out. It can also have
[`keep_data`](#the-data-of-other-plugins).

### What is kept

A fresh server goes on with what the one before it had, as after a normal stop and start. That is the world
with its nether and end, the players, the operators, the whitelist, the bans, the data of your plugin and of
those that [start with it](#the-data-of-other-plugins), the worlds that plugins have made, and whatever else is
new in the server's directory, such as the folder of a plugin that keeps its files outside of `plugins/`.

The old server stops as any server does: `isStopping()` is true in `onDisable`, players close what they have
open, and shutdown hooks run. Your server's settings (`server.properties`, `bukkit.yml` and the like) come from
`propel.toml` each time.

What a plugin that doesn't start with yours changes in the server's directory is not kept, and the session says
so. With `keep_data` it is.

### What is different from a normal server

Whoever joins becomes an operator. Up to Paper 1.20.4, bans start over, and what a player has on the cursor or in
a crafting grid goes back into the inventory at a reload, where a normal stop drops it.

Scoreboards, boss bars, command storage and maps start over with every fresh server, except in native mode. The
dev world is loaded under its own name there, after an empty default world: a plugin that takes
`getWorlds()[0]` for the one that players are in needs `--mode native`. Folia and Fabric only run
natively, and there the world starts over with every change.

In native mode, the old server goes on without its plugins until the next one is there. Whoever has another
Minecraft version and plays with the help of ViaVersion can be sent away meanwhile, and gets in again after that.

### The server and its snapshot

The server has to be Paper 1.19.4 or newer. Propel Dev was tried on 1.19.4, 1.20.4, 1.21.1, 1.21.11 and
26.3. Before 1.21.4, Paper can only save all worlds at once, which it says in the log at each reload.

A server gets its support for materials from before 1.13 with the snapshot, so a plugin that asks for one
doesn't make each reload wait for it. Paper's warning about that (`Initializing Legacy Material Support`)
is then only in the snapshot's log. A regular server has both, the warning and the wait of a few seconds.

The `warmup` commands of `propel.toml` run once, before the snapshot, and so without your plugin and those
that start with it. What a command is to set up in one of them belongs in the plugin's data: do it in the
game, and it is kept.

Before the snapshot, Propel also logs in a test player once, so that the first real one does not wait. If
that fails, the session goes on and says why. `propel dev --refresh` tries it again, and
`warmup_join = false` under `[snapshot]` does without it.

### The files in `.propel/`

The world is kept in `.propel/`, which belongs in `.gitignore`. Without a `propel.toml` the session asks
once about the Minecraft EULA; `propel dev init` writes a recipe instead. The answer is kept in `.propel/`
for later sessions, also that of `--eula`. Where a `propel.toml` says no, `--eula` is for one session alone.

`propel dev clean` deletes the world and [all else that is kept](#what-is-kept): the players, the whitelist, the
bans, the plugins' data, their worlds and their folders. The operators and the accepted EULA stay, unless you
add `--all`. It asks first, but not with `--yes`, and refuses while a session runs, where
`propel dev reload --fresh-world` does the same without a question.

### The data of other plugins

The plugins that yours builds on (its `depend` and `softdepend`), and those that build on yours, start
with it in every fresh server, and what they keep in `plugins/<name>` comes along. The session names them
with the reason, which can also be in another plugin's `paper-plugin.yml`:

```text
➜  Start with it:  Vault (Shop builds on it), ShopSigns (builds on Shop)
```

Their own start is part of every reload that is not a patch. When one of them is stuck with bad data, `d` +
Enter gives it new data and keeps your world. A plugin that hands itself to yours in its constructor, as
ViaBackwards does to ViaVersion, comes too late for that and does not load: it needs `--mode native`.

The server's other plugins are in the snapshot already, which makes a reload faster, but starts their data
over with every fresh server. The session names those that have any as it starts:

```text
➜  Data not kept:  LuckPerms (to keep it, add keep_data = ["LuckPerms"] under [dev] in propel.toml)
```

With that line, LuckPerms starts with your plugin, too, and its data comes along from the next server on:

```toml
[dev]
keep_data = ["LuckPerms"]
```

That has its price in every reload that is not a patch, as LuckPerms starts anew each time: loading the
plugins takes about 1.1 s with it and 0.4 s without. So name only those whose data you need. What they build
on, and what builds on them, starts with them. A `softdepend` in your `plugin.yml` does the same, but it also
goes to the real servers with your plugin.

The session also tells you when a plugin has saved something that is lost this way. `--mode native` keeps the
data of all, and needs no `keep_data`. What a plugin saves only as the server stops is lost without a word.

Some plugins can only load as a server starts, so native mode alone keeps their data, and that of the
plugins they need. These are the ones with a `paper-plugin.yml` that

- has a `bootstrapper` or a `loader`, or
- has no `plugin.yml` beside it, or one that asks for more, such as `libraries`, another `load` or
  another `depend`.

### Files from your project

A file that `propel.toml` copies to the server is yours: every fresh server gets it again, whatever has been
made of it in the game. For one that only gives the server something to start with, say `if_missing`:

```toml
[[files]]
src = "dev/shops.yml"
dest = "plugins/Shop/shops.yml"
if_missing = true
```

With it, the file is copied only where the server has none yet, and what becomes of it there stays. In native
mode that works for every file of the server's that is [kept](#what-is-kept). Otherwise it does for
`plugins/<name>/` of your plugin and of those that start with it. Every other file is copied each time, and on
Folia and Fabric all of them are, as nothing is kept there. Operators are kept without it, but in native mode
a copied `ops.json` needs it for that. They all have level 4 then.

When you change such a file, the server still keeps its own, and a session that is running says so. To start
from yours:

- `d` + Enter gives the plugins that start with yours new data. Your plugin's own stays, and so does the
  world.
- `r` + Enter or `propel dev reload --fresh-world` starts the world over, with all else that is
  kept but the operators.
- For this file alone, end the session and delete the server's copy, below `.propel/dev-world/@plugins/`
  (in native mode `.propel/native/dev-world/@plugins/`, and for the operators `.propel/native/ops.json`).

With `propel box`, and wherever else Propel makes a server from your `propel.toml`, it starts with your
file. Propel and Propel Box know `if_missing` from the first release after 0.2.0 on. `propel dev` also works
with an older Propel.

### Ports of your plugin

A plugin that listens on a port of its own, such as one with a web map, gets it from `propel.toml`:

```toml
[network]
ports = [8110]
```

The port is then at the same number on your machine, for as long as the session runs and whichever server
is behind it. So the links that the plugin makes itself work too. The session shows it below the address
to join at:

```text
➜  Join:  127.0.0.1:25600
➜  Port 8110:  127.0.0.1:8110
```

The plugin has to listen on `0.0.0.0`, as most do. On `127.0.0.1` it answers only inside the server. The
session says so if the port is open by the end of `onEnable`, but not of one that a thread opens later.

If something else on your machine has that number, or `--port` does, the session goes on. It says so and
shows the address at which Propel has the port instead, and tries the number again with each fresh server.
Only your own machine can reach these numbers. Below 1024 your system may want administrator rights for
them. Except on Folia and Fabric, Propel Dev needs one port of its own, 7173, which leaves 18 for you.

### Builds of more than one project

In a Gradle build of several projects, start `propel dev` in the one with your plugin. The session finds
out which other projects take part in building it, and watches their `src` and build files as well. That
goes for a library that the plugin compiles against, and just as well for another plugin whose jar a task
copies to where `propel.toml` names it:

```kotlin
val copyBoats = tasks.register<Copy>("copyBoats") {
  from(project(":boats").tasks.named("jar"))
  into(layout.buildDirectory.dir("server-plugins"))
  rename { "Boats.jar" }
}
tasks.matching { it.name in listOf("propelMetadata", "propelMetadataFast") }.configureEach {
  dependsOn(copyBoats)
}
```

The session adds these two tasks to every build that it runs. In any other they are not there, and Gradle
leaves the hook alone.

```toml
plugins = ["build/server-plugins/Boats.jar"]
```

A save in `boats/src` then builds both, and the next server has the new jar. The build files of the projects
above those count too, such as the root's. If Gradle can't even start because one of the build files is
wrong, all of them are watched until it can.

Such a jar can also come from a build that has nothing to do with yours, as of a project in the folder
beside it. `propel.toml` names nothing outside its own project, so have the other build put it there:

```kotlin
// ../bank/build.gradle.kts
tasks.jar {
  destinationDirectory = file("../shop/server-plugins")
  archiveFileName = "Bank.jar"
}
```

With `plugins = ["server-plugins/Bank.jar"]`, a running session then takes each new one.

If a jar that `propel.toml` names from outside a `build` directory changes while Gradle runs, Gradle runs
once more, so that your plugin is built against what its server gets.

The projects of an included build (`includeBuild`) and `buildSrc` are not watched: after a change there,
press `s` + Enter or run `propel dev reload`.

### The dev world elsewhere

`.propel/dev-world/<name>` is a complete Minecraft world, with the nether, the end and the players in it.
End the session, and it can go to a box or to any other server of the same Minecraft version:

```bash
propel box run --world .propel/dev-world/world
```

In native mode it is `.propel/native/dev-world/<name>`. The other way round, put a world into the project
and name it in `propel.toml`. The dev world starts from a copy of it, the first time and after a reset
(`r` + Enter):

```toml
[world]
path = "worlds/arena"
```

A world of an older Propel Dev becomes a complete one with the next session. It gets its `level.dat`
once that session has saved it.

### A session in the background

```bash
propel dev --detach        # returns once the server is ready, or fails and says why
propel dev status          # whether the server has what was last saved, and where to join
propel dev reload          # build and take a fresh server, whatever has changed
propel dev logs -f         # what the session says and has said, until it ends
propel dev stop            # save the world, stop the server and end the session, whoever has started it
```

`--detach` goes with all options of a session, and prints the address to join at. If the server doesn't get
ready, also because the plugin does not build, nothing stays behind in the background. The same goes for a
command that is cut off before that, with Ctrl-C or by `timeout`. Only one that is killed (`kill -9`, or the
`timeout` of Python's `subprocess`) has no time to end the session, which then goes on, and with
`--fresh-world` also starts the world over. `propel dev stop` ends it.

Once it is ready, the session goes on when the terminal is closed, and reloads on every save. Stop it before
you log out or shut the machine down, as Propel itself may end first then. What is lost with a server that ends
like that is what a normal one would lose with its machine: Minecraft saves the world every five minutes, and
once a minute the session copies what is on the server's disk by then, without stopping the server. That takes
some of the server's memory for a moment. Where it has too little for all that has changed, the session leaves
that to the next reload.

A session that is killed itself, by `kill -9` or as the machine runs out of memory, cannot save its world. Its
server goes on, though, and the next `propel dev` goes on with that one: it saves the world, and whoever is
online stays. Only if that server is gone or does not answer is what has changed since the last such copy lost,
and the session says so.

Where a session runs already, in a terminal too, `--detach` waits until that one is ready and prints its
address. So it does no harm to run it once more. It only fails if you give an option that the session was not
started with, such as another `--port`. It says whether it has started the session: a script should end it
with `stop` only then, as it may be the one that you have open in a terminal.

With `--timeout DUR`, `--detach` waits no longer than that, and the session goes on starting. `--detach` or
`status --wait` wait for it again. If it doesn't get ready meanwhile, it ends, and `status` says why.

The other four are for the session of the project in whose folder they run, also for one in a terminal. A
save is noticed at once: `status --wait` returns when the server has it, and fails with the reason if it
does not get there. `reload` waits in the same way. `stop` where no session runs is no failure. It fails with
the exit code 11 if the world could not be saved, and if it cannot tell, as with a full disk.

What `--fresh-world` and `--fresh-data` delete, in `reload` as well as for `r` and `d`, goes only when a new
server is about to take the old one's place. If the plugin doesn't build, all of it stays, also with the next
save: ask again then. The same goes for a `reload` that you break off with Ctrl-C before that. Otherwise the
answer says that the world was started over, or the data of which plugins, also if the new server then
doesn't start, or the plugin doesn't load there. When its `--timeout` is over a `reload` goes on, and
`status` tells what has become of it.

On Windows, a time limit that ends only `propel` itself, as that of Python's `subprocess` does, leaves the
`reload` waiting out of sight: with `--fresh-world` the world is still deleted.

| Option                   |                                                                            |
|--------------------------|----------------------------------------------------------------------------|
| `--detach --timeout DUR` | wait no longer than this; the start goes on                                |
| `status --wait`          | wait until the server has what was last saved                              |
| `status --timeout DUR`   | the same, but for no longer than this                                      |
| `reload --timeout DUR`   | wait no longer than this; the reload goes on                               |
| `reload --fresh-data`    | give the plugins that start with yours new data                            |
| `reload --fresh-world`   | delete the dev world, and start it and all data over; there is no question |
| `logs -f`                | go on with new lines until the session ends                                |
| `logs --tail N`          | only the last N lines                                                      |

When `--timeout` is over, the exit code is 10, and the message says what the session is still doing, or that
it does not answer.

What the session says is in `.propel/session.log`, up to 10 MB of it, until the next session begins.

With `--json`, `--detach`, `status` and `reload` print the session on one line, and `--detach` also whether it
has `started` it (`true` or `false`):

```json
{"state":"ready","server":"ins_01MAQD","address":"127.0.0.1:25600","ports":[{"number":8110,"address":"127.0.0.1:8110"}],"code_from":1798229914421,"pid":41234}
```

`state` is `ready`, `working` or `failed`. A session that has failed has a `problem` as well, with a `code`, a
`message` and `lines`, and one that is working often says what it is `doing`. `code_from` is when the build of
the code that runs there began, in milliseconds since 1970. `kept` is `world` or `data` if the last reload was
to start that over and did not, and `started_over` if it did, also if it failed after that. With `data`,
`started_over_plugins` lists whose it was. What a session does not have is left out.

### Console commands from a script

`propel dev exec` runs a console command on the server of the session that runs in this project, from
another terminal, a script or an agent. It needs no name or id, also not after a reload:

```bash
propel dev exec "myplugin status" --expect "ready"
```

It prints what the server logs in answer, also messages that a plugin sends as chat components. With
`--expect` it waits for a line that matches the regular expression and prints that one alone. Use it for
anything that answers late: without it, the command ends as soon as the log is quiet.

A command that throws an exception fails. Its answer is printed, the exception behind it is named, and the exit
code is 12:

```
✗ "shop load" threw java.lang.IllegalStateException: no such shop
```

With `--expect`, a line that matches before the exception is logged still passes, and one in what is logged of
it or later doesn't. Then only the exception is printed, and where it was. Fabric does not log what a command
throws, so there it takes an `--expect`. An exception that a plugin catches and logs itself doesn't count, nor
does one in a task that the command starts.

Otherwise the exit code is 0 as soon as the server has taken the command, also if it says "Unknown command".
Only `--expect` makes it a check.

It meets the plugin as you last saved it, also right after the save: the session looks at the files first,
and the command waits for the build and the reload that follow. A command that a reload interrupts is sent
to the new server as well.

If the last save does not get to a server, the command does not run and fails with the reason:

```
✗ The last build failed
  src/main/java/com/example/shop/Shop.java:12: ';' expected
  The server still runs the code from 3m12s ago. For that, add --allow-old
```

`--allow-old` sends it to that server all the same, and says on stderr that it did, whatever comes of the
command. With `--json`, `old_code` is `true` then, in the answer or in the error's `details`. That is for
commands that have nothing to do with your code, such as `time set day` while a class is half written.
Without a server, as after a crash, it fails too.

| Option           |                                                                    |
|------------------|--------------------------------------------------------------------|
| `--expect REGEX` | wait for a line that matches, and fail without one                 |
| `--timeout DUR`  | how long that may take (`30s`), not counting the session           |
| `--allow-old`    | if the last save did not build, use the server with the older code |
| `--json`         | `{line, expect, matched, lines}`, errors on stderr                 |

What is not watched is not waited for either. These saves go unnoticed:

- in `buildSrc` or an included build
- in a script plugin, such as `gradle/publishing.gradle.kts`, or a version catalog other than
  `gradle/libs.versions.toml`
- in sources outside `src`
- of a jar outside the project, such as one in `~/.m2` (one in `libs/` that your build uses is watched)

After such a save, `propel dev reload` builds and takes a fresh server, as `s` + Enter does in the
session's own terminal.

### The first start

In native mode there is a snapshot for every build, made with Propel's own defaults. Of the server's start,
the session then shows the warnings, the errors and what is about your plugin, or all of it if your plugin
doesn't run or with `-v`. Otherwise the server of a session starts from a snapshot that Propel makes once
and keeps. From the second session on, it starts while Gradle still compiles. The session says which server
that is:

```text
➜  Server:  paper@26.3#278 · 1.5 GiB (dev's default; [vm] memory_mib in propel.toml changes it), 4 CPUs · snapshot from 3h12m ago
```

`propel dev new` and `init` write the newest build of Paper into `propel.toml`, as in
`type = "paper@26.3#278"`, so everybody who has the file gets the same server. `propel dev --refresh`
puts the newest one there, and so does `propel dev warm --refresh`. Without a number, or without the file,
the session takes the newest build that there is when it makes the snapshot. It keeps to that one while the
snapshot lasts, or until `--refresh`.

That snapshot is made in two layers. The lower one is the bare server, which all projects with the same
version and settings share, so Paper starts once for all of them. On top of it comes a project's own,
with the plugins that have nothing to do with yours. It takes seconds to make. A change of those plugins or
their files makes another one of these, and a change of the server itself (its version, settings, memory or
files outside `plugins/`) both.

Where neither is there and the project takes both, the session's first server is built as a whole instead,
as that takes one server and not two, and the lower layer is made in the background while you work.
The next sessions start from that same server for as long as nothing in it changes. The first change of
a plugin in it, of a file that goes with one, or of a plugin that starts with yours has the project's own
layer made on the lower one, and from then on the sessions start from that. If the lower one is not done by
then, such a change in a running session waits for it, or has both made if nobody is at work on it. That takes
longer, half a minute or so, and the session says that it is only this once. A
session that begins without it has its first server built as a whole again. Any other reload that needs a
snapshot of its own comes before the work in the background, and nothing is said when that does not work out.
`--refresh` has both layers made at once.

The jar of a published plugin (`modrinth:` or a URL) is kept on your machine. One that is there is not looked
up again, so a reload with it needs no internet. `--refresh` looks once whether its author has replaced it.

`propel dev warm` makes the lower layer ahead of time, and is done at once if it is there. In a project
it goes by `propel.toml`. With `--paper 26.3` it is the server that `propel dev new` gives a project of
that version, so it needs no project at all. `--paper 26.3#40` asks for a certain build, here and in
`propel dev new`. A project whose server was built as a whole gets that one with its next change, or with
`propel dev --refresh`. The command asks no questions, so it can run unattended, but only with an
accepted Minecraft EULA: `eula = true` in `propel.toml`, or `--eula`. Without a `propel.toml` it goes by the
Paper version of the build. A project that names none there either has a server of 1.21.11, also in a session,
which says so. It stays with that one, as a newer Paper would convert its dev world for good.
`propel dev new --warm` and `propel dev init --warm` do the same for the project they set up, which is done
whatever comes of it. Servers that cannot share this layer are refused: Folia, Fabric, one with a jar of
its own, with a plugin's jar or an update that `[[files]]` copies into `plugins/`, with `[java]`
arguments that name a file there, or with one of the settings below. For a project with a plugin that
downloads something (see below) it makes the bare server, and only a session the one with the downloads.

Where a plugin has to be there as the server starts, or the recipe says something about that start
(`warmup`, `ready`, `settle`, `prep` or `bake = true` under `[snapshot]`), the snapshot is built as a
whole instead, and the session says why. `layers = false` under `[snapshot]` asks for that every time, in
Propel itself as well, and `--no-layers` for one session, for example to see whether a plugin minds being
loaded late. One that refuses is not tried again until it changes, or `--refresh` asks for it.

On Paper 1.20.5 to 1.21.11, one reason is "Paper first has to translate Addon.jar". Paper does that with
every plugin that doesn't say by which names it calls Minecraft's classes. With one that you build yourself,
it does it again after each change. If that plugin uses no server internals (`net.minecraft`,
`org.bukkit.craftbukkit`) by Spigot's names, spare it that in its build:

```kotlin
tasks.jar { manifest { attributes("paperweight-mappings-namespace" to "mojang") } }
```

Where `propel.toml` says nothing else, the server has 1.5 GiB of memory, which is less than Propel's own
default as the server is made often, and Propel's default number of CPUs. Both can be set under `[vm]`,
with `memory_mib` and `vcpus`. With a `heap` under `[java]` alone, the memory is Propel's default.
What the server changes on its disk since its snapshot is held in that memory too. Where next to none is left,
the session says so, as a server gets very slow then and nothing in its log says why.

Some plugins download their libraries as they start. Propel Dev recognizes them by the addresses in
their jars, and has them do it while the snapshot is made. If one goes unrecognized and fails without a
network, or is to have what it can do without, set `bake = true` under `[snapshot]`. BKCommonLib needs
that on Paper before 1.20.5. With `egress = "nat"` it also spares each fresh server the download.

They do it in the lower layer, which starts with them and nothing else of the project first. It then has
their downloads and not them, and they are loaded like the others. Projects with the same versions of them,
and the same files for them in `propel.toml`, share it. They also share what such a plugin makes at its first
start, such as a generated key. So a change of another plugin takes seconds beside them, and works without a
connection to the internet. A new version of one makes both layers.

If one of them does not run there, as without that connection, the server is built as a whole, and the
next session tries again. For one that downloads nothing after all, `bake = false` under `[snapshot]` spares
the server that start. It is also built as a whole, with each change of any plugin in it, if one of them
needs yours, or another jar in the project, to start at all. Then `egress = "nat"` under `[network]` helps:
every server has a network, and only the first change waits for the lower layer.

`dev-cache` in `propel`'s directory (`PROPEL_HOME`, else `~/.propel`, or `%LOCALAPPDATA%\propel` on Windows) has copies of the plugins that were downloaded. What has not been needed for a
month goes by itself, and all of it can be deleted at any time. It also lists the projects that a session runs
in.

### Switches for trouble

No normal day needs these. They are variables in the environment of `propel dev`:

| Variable                      |                                                                     |
|-------------------------------|---------------------------------------------------------------------|
| `PROPEL_DEV_MEMORY_MIB=3072`  | another default for the server's memory, for all your projects      |
| `PROPEL_DEV_PARALLEL_START=0` | no server before Gradle has compiled                                |
| `PROPEL_DEV_LAYERED=0`        | as `--no-layers`, also for `warm` and `--warm`, which refuse then   |
| `PROPEL_DEV_SMART_COLD=0`     | make both layers before the first server, not one in the background |
| `PROPEL_DEV_WARMUP_WORLD=1`   | load a world before the snapshot, so that the first one is faster   |

### In scripts

Every command takes these, before and after its name. `propel -q dev warm` means the same as
`propel dev warm -q`.

| Option            |                                                                                     |
|-------------------|-------------------------------------------------------------------------------------|
| `--json`          | the answer as one line of JSON; `exec`, `--detach`, `status`, `reload`, `stop` and `logs` have one |
| `-q`, `--quiet`   | only results, warnings and errors                                                   |
| `-v`, `--verbose` | also what the runtime says of an error, and in native mode all of the server's start |
| `--host URL`      | use the runtime at this address, not your own                                       |

What was asked for goes to stdout, such as the lines that `exec` and `logs` print. All else goes to stderr, also
what a session shows. With `--json` an error is one line of JSON on stderr. Where nobody can answer, a
command that has a question ends with 14 and names the option that answers it.

| Exit code    |                                                                                  |
|--------------|----------------------------------------------------------------------------------|
| `0`          | it worked; also a session that Ctrl-C or `stop` has ended                        |
| `1`          | a bug in Propel Dev, or a check of `propel doctor` that failed                   |
| `10`         | what `--expect` waits for did not come, or `--timeout` is over                   |
| `11`         | the server crashed, or could not be made or started, or a download failed; `stop` could not save the world |
| `12`         | the last save did not build, the plugin did not load, or a command of `exec` threw |
| `13`         | the Propel runtime doesn't answer, is too old or has no room for the server; another session runs here; the port is taken |
| `14`         | a wrong argument, a `propel.toml` that is refused, or no project or session here |
| `130`, `143` | stopped by Ctrl-C or `kill` before the end, or a question was answered with no   |

## Install

`propel install dev` installs Propel Dev as a module of [Propel](https://github.com/propelmc/propel),
with a Java runtime of its own. Building a plugin still needs a JDK (17 or later) for Gradle:
`JAVA_HOME`, `java` on the `PATH`, or on macOS whatever `/usr/libexec/java_home` names.
`propel doctor` checks both.

## Build

Needs Java 21 or later.

```bash
./gradlew :cli:shadowJar
./propel-dev --help
./gradlew :cli:bundleArchive   # the release archive for this machine, in cli/build/dist
```

`PROPEL_MODULE_DEV=/path/to/propel-dev/propel-dev propel dev …` has `propel` run this checkout in
place of the module it installed. See [AGENTS.md](AGENTS.md) for the architecture and tests.

## License

[Apache License 2.0](LICENSE)
