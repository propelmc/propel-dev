# 0007 — The dev world is a secondary world

**Status:** Accepted 2026-07-24 in PaperPlane; amended for Propel Dev: the server's default world
is void, and the files arrive in a VM.

## Context

Every structural change starts a fresh server, and a fresh server needs the world as the developer
left it, not as it was when the snapshot was taken.

- **Bukkit cannot unload the default world.** `unloadWorld` refuses it. A design that refreshes
  "the world" in place is therefore impossible.
- **The order matters.** If the plugin loads before the world is refreshed, its `onEnable` captures
  a `World` that the refresh then invalidates, and it holds on to an unloaded world for the rest of
  the session.
- **A save that returned is not a save that finished.** Paper's plain `World#save()` returns once
  the save has been scheduled.

## Decision

- **The dev world is a secondary world**, and the server's own `level-name` points at a small world
  nobody visits.
- `worldRefresh` refuses what cannot work (a blank name, the default world, no `level.dat` yet).
  Then it unloads an earlier incarnation **without saving it**, since the files on disk are the
  truth now, moves its players to the default world meanwhile, and loads. It always answers, also
  when something throws.
- **The refresh comes strictly before the load of the plugin.**
- `saveComplete` is sent only after `World#save(flush = true)` has returned for every world.
- `worldWarmup` loads and unloads a throwaway world. The first load of a world in a JVM costs about
  0.4 s of class loading and compiling, which is better paid before the snapshot.

## Why the protocol version is checked

This change first went in without a new protocol version, on the grounds that both ends ship as one
artifact. But a **running server holds the companion it was started with**, and so does a snapshot.
A newer CLI met an older companion, both claimed the same version, and the CLI waited 30 s for an
answer to a message the companion had never heard of. The version has to change with every change of
shape.

## Amendment: worlds in a VM

- The synthesized recipe makes the default world `_propel_void`: a flat world without layers, so
  there is nothing to generate, light or save. The world the project's recipe describes becomes the
  dev world.
- The base snapshot runs the warmup through the companion's console command,
  `propeldev warmup-world`, as a `[[snapshot.warmup]]` step.
- PaperPlane copied worlds with the file system's copy-on-write clones. The CLI shares no file
  system with the VM, so that code was not carried over; milestone M2 and M3 bring the sync.

## Consequences

Measured on Paper 1.21.11: warmup 294 ms, first refresh 79 ms, repeated refresh 20 ms.

Three facts that only a real server showed, and MockBukkit did not:

- **A copied world carries the original's UUID**, and Bukkit refuses two worlds with one UUID with
  no more than a line on the console. The companion deletes the copy's `uid.dat`, but only when the
  two really collide.
- So a UUID cannot prove that a world was reloaded. `worldReport` says so itself, in `reloaded`.
- **Paper still writes chunks after `unloadWorld` returned**, and can bring a deleted directory
  back. The warmup world is therefore deleted in the background, with retries.

Unverified: the `level.dat` check on Paper 26.x, whose world layout may differ.
