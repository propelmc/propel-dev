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
the players and the plugin's data as they were; whoever is online is handed over and stays connected.

| Key           |                                      |
|---------------|--------------------------------------|
| `s` + Enter   | take a fresh server now              |
| `r` + Enter   | start the dev world over             |
| Ctrl-C        | save the world and stop the server   |

| Option            |                                                                          |
|-------------------|--------------------------------------------------------------------------|
| `--port N`        | the port to join on; Propel picks one otherwise                          |
| `--fresh-world`   | start the dev world over first                                           |
| `--no-instant`    | never patch, always take a fresh server                                  |
| `--mode native`   | load the plugin as the server starts; chosen by itself where it has to be |
| `--debounce MS`   | how long the files have to be quiet before a build (300)                 |

Scoreboards, command storage and maps start over with every fresh server, except in native mode.

The world is kept in `.propel/`, which belongs in `.gitignore`. Without a `propel.toml` the session asks
once about the Minecraft EULA; `propel dev init` writes a recipe instead.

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
