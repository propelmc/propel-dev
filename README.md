# Propel Dev

Live development of Minecraft plugins, on [Propel](https://propelmc.dev).

> **In development.**

```bash
propel dev             # start the dev server and reload on every save
propel create          # a new plugin project, in Java or Kotlin
propel dev init        # add Propel Dev to an existing Gradle project
propel dev clean       # delete the dev world
```

## The dev session

`propel dev` builds the plugin, starts a server with it and watches the project. A change inside
method bodies is patched into the running server. Any other change gets a fresh server, with the world,
the players and the plugin's data as they were, and the data of the plugins it depends on; whoever is
online is handed over and stays connected.
Only a server of another kind, as after a change to `propel.toml`, has to be joined again.

| Key         |                                       |
|-------------|---------------------------------------|
| `s` + Enter | take a fresh server now               |
| `d` + Enter | start the other plugins' data over    |
| `r` + Enter | start the dev world and all data over |
| Ctrl-C      | save the world and stop the server    |

| Option            |                                                                          |
|-------------------|--------------------------------------------------------------------------|
| `--port N`        | the port to join on; Propel picks one otherwise                          |
| `--fresh-world`   | start the dev world and all data over first                              |
| `--no-instant`    | never patch, always take a fresh server                                  |
| `--mode native`   | load the plugin as the server starts; chosen by itself where it has to be |
| `--debounce MS`   | how long the files have to be quiet before a build (300)                 |

Scoreboards, command storage and maps start over with every fresh server, except in native mode. The
dev world is loaded under its own name there, after an empty default world: a plugin that takes
`getWorlds()[0]` for the one that players are in needs `--mode native`. Folia and Fabric only run
natively, and there the world starts over with every change.

The plugins in your plugin's `depend` and `softdepend` start with it, in every fresh server, and what
they keep in `plugins/<name>` comes along. Their own start is part of every reload that is not a patch.
When one of them is stuck with bad data, `d` + Enter gives it new data and keeps your world. A file that
`propel.toml` copies there always wins over what the last server left. Two kinds start with the server
instead, without the data of the last one, except in native mode: plugins with `load: STARTUP` and those
with a `paper-plugin.yml`.

The `warmup` commands of `propel.toml` run once, before the snapshot, and so without those plugins. What
a command is to set up in one of them belongs in the plugin's data: do it in the game, and it is kept.

The world is kept in `.propel/`, which belongs in `.gitignore`. Without a `propel.toml` the session asks
once about the Minecraft EULA; `propel dev init` writes a recipe instead. `propel dev clean` deletes the
world and all data, and refuses while a session runs, where `r` + Enter does the same.

## Build

Needs Java 21 or later.

```bash
./gradlew :cli:shadowJar
./propel-dev --help
```

`propel` finds `propel-dev` on the `PATH`, so linking the launcher there makes `propel dev` use this
checkout. See [AGENTS.md](AGENTS.md) for the architecture and tests.

## License

[Apache License 2.0](LICENSE)
