# 0004 — One TCP connection between the CLI and the companion

**Status:** Accepted 2026-07-21 in PaperPlane; amended for Propel Dev: a fixed port that Propel
forwards, and no files.

## Context

The CLI and the companion used to exchange JSON files. Both sides polled, so every hop cost
100–250 ms; progress could not be streamed; and a good part of the code only protected readers from
half-written files.

One finding shaped the replacement: **a connection proves little.** A kernel completes handshakes
for a listener that never accepts, and a port forwarder accepts on behalf of a server that is still
booting. Even an authenticated connection only proves that the companion is enabled, not that the
server has finished starting.

## Decision

- **NDJSON over TCP**: one JSON object per line, told apart by `type`, requests matched to their
  answers by `requestId`. Not a Unix socket, which neither crosses a VM's boundary nor works the
  same on Windows.
- **The companion listens and the CLI dials**, again and again until the companion answers. A
  connection authenticates with a token (`hello`, `welcome`), and a newly authenticated one
  replaces the one before.
- **A dropped connection is the crash signal.** Every wait in the CLI ends when it drops.
- **Readiness is a message of its own**: the companion sends `ready` on `ServerLoadEvent`, and
  repeats it in the `welcome` for a CLI that connects later.
- **The version is checked for equality.** See [0007](0007-world-refresh-primitive.md) for why
  that matters even though both ends ship together.
- **Every message can be recorded** (`ProtocolTee`), and the replay tests of both modules run on
  recordings of real sessions.

## Amendment: across a VM's boundary

PaperPlane's companion bound a random loopback port and published it, with the token, in a file
next to the server. The CLI of Propel Dev shares no file system with the server, so:

- The companion listens on **port 7173 in the guest**. The synthesized recipe lists it under
  `network.ports`, and Propel forwards it to the developer's loopback.
- **The base snapshot holds no token.** Anyone who restores it would know it. The CLI puts a new
  one in the instance's metadata, and the companion reads it from Propel's metadata service after
  each restore (milestone M2). Until it has one, it refuses every connection.
- Protocol 6 drops what only a reload in the same JVM needed: load strategies, leak reports and the
  action they asked for.

## Consequences

- A message arrives in about the time the network takes.
- Reports are not durable: one sent while no CLI is connected is lost. A CLI that comes back asks
  again, under a new id.
- The companion has threads of its own for the socket. Every message still hops to the server's
  main thread before it touches anything.
