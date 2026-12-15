# 0001 — The companion hosts the plugin

**Status:** Accepted 2026-07-20 in PaperPlane; amended for Propel Dev: loading only, no unloading.

## Context

The dev loop has to bring a freshly built plugin into a server that is already running. Paper has
no supported way to do that: it discovers plugins once, at boot, and its `PluginClassLoader` is
internal and changes between versions.

The first attempt rewrote the bytecode of the user's `JavaPlugin` at load time so that its
constructor would tolerate running outside Paper's loader. That worked, but it was surgery on an
unstable internal contract that no compiler checks.

`JavaPlugin`'s constructor has a public way in, though. If the class was loaded by a
`ConfiguredPluginClassLoader` (a Paper interface since 1.19.3), the constructor calls `init(this)`
on that loader, which is the path Paper's own loader takes.

## Decision

- **Paper only ever sees the companion.** The developer's plugin is not in `plugins/`. The
  companion loads it when the CLI asks.
- `DevPluginClassLoader` implements `ConfiguredPluginClassLoader`, so Paper's unmodified
  constructor initializes the plugin through an interface the compiler checks. The loader looks in
  the plugin first and then in the other plugins, with a guard against cycles.
- `InnerPluginHost` runs the load: validate `plugin.yml`, build the loader, instantiate, register
  the plugin in the plugin manager's lookup maps, register commands and permissions through public
  API, enable.
- All reflection lives in `ReflectionProbe`, which checks its assumptions once and refuses to work
  on a Paper version that breaks one, rather than degrade in silence.
- **A plugin that must exist at boot is never hosted.** One with `load: STARTUP`, a
  `paper-plugin.yml` or a `PluginBootstrap` is baked into the snapshot instead and loaded by Paper
  itself (`native` mode).

## Amendment: loading only

PaperPlane also unloaded and reloaded plugins in the same JVM. That was most of the host's code,
since everything a plugin registers has to be found and taken back, and it stayed best effort: a
JVM cannot be made to let go of a classloader, so each reload could leak the one before.

Propel Dev does not need it. A structural change gets a server restored from the base snapshot,
which has never run the plugin. So the host serves **one load per server** and refuses a second.
Unloading, leak tracking and heap dumps were not carried over.

## Consequences

- A Paper change that breaks an assumption is a clear error when the first plugin loads.
- Whatever Paper does for its own plugins beyond loading classes (commands, help, Brigadier,
  permissions) the host has to do as well.
- No state of an earlier build can be observed by a later one.
