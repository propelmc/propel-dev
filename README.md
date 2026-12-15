# Propel Dev

Live development of Minecraft plugins, on [Propel](https://propelmc.dev).

> **In development.** Creating and setting up projects works. The dev session itself does not exist
> yet: `propel dev` checks the project's configuration and stops.

```bash
propel create          # a new plugin project, in Java or Kotlin
propel dev init        # add Propel Dev to an existing Gradle project
propel dev clean       # delete the dev world
```

## Build

Needs Java 21 or later.

```bash
./gradlew :cli:shadowJar
./propel-dev --help
```

`propel` finds `propel-dev` on the `PATH`, so linking the launcher there makes `propel dev` use this
checkout. See [AGENTS.md](AGENTS.md) for the architecture and the tests, and
[docs/adr](docs/adr/README.md) for the decisions behind them.

## License

[Apache License 2.0](LICENSE)
