# 0005 — The instant lane: method bodies, and nothing else

**Status:** Accepted 2026-07-22, amended 2026-07-23 in PaperPlane; carried over to Propel Dev as it
is.

## Context

A JVM can replace the body of a method while the program runs. For a one-line edit nothing is
faster, and no state is lost. Two things stood in the way of trusting it:

- Some changes to a method body are accepted by the JVM but never take effect, since the code has
  already run and never runs again: a static initializer, `onEnable`.
- A patch says nothing about whether the server runs the build the patch was computed against.

**The worst outcome is code that looks patched but is not.** Escalating needlessly costs one server
restore. Patching wrongly costs the developer an afternoon of debugging code that was never live.

## Decision

Every rebuild first goes through a lane that patches method bodies, if it can vouch for the result,
and otherwise escalates to the full swap with a named reason.

- **The CLI classifies.** It compiles (`classes` only, never a jar) and compares the output with
  the **baseline**, the last output confirmed to be in the live server. The change is one of:
  - `NONE`: nothing a server could observe. Nothing happens.
  - `BODY_ONLY`: only the bodies of methods that exist on both sides.
  - `UNSAFE`: everything else, each with its reason.
- **What cannot take effect is unsafe**, even where the JVM would accept it: `<clinit>`, the
  lifecycle methods of the plugin's main class, annotated methods (frameworks scan them once),
  fields, hierarchy, resources.
- **The baseline moves only on confirmation**, class by class: a full swap that succeeded, or a
  patch the companion reports as applied.
- **The companion verifies before it applies.** The agent records the CRC32 of the bytes each class
  was defined from. A patch carries the CRC it expects, and any mismatch refuses the whole request.
  - Paper re-encodes a natively loaded plugin's classes while loading them, so there the recorded
    CRC never matches the build. The companion then compares the bytes of the loader's own source.
    This is why the Gradle plugin stamps `paperweight-mappings-namespace: mojang` into the jar:
    without it, Paper remaps the jar first and the source differs too.
  - Retransforming a class to read its bytes back does not work: HotSpot hands out a reconstituted
    class file, which differs from the loaded one.
- **The server says what it can do.** Without the agent it reports no capability, and the CLI never
  tries.
- **Every rebuild ends in exactly one line**: patched, no changes, or escalated and why.

## Why not added methods and classes

An earlier version also patched those, on a JetBrains Runtime. That tier was removed after a day:

1. A review found twelve ways to vouch for stale code, and most of them were in that tier. Its
   failures are silent; those of body-only patching are refusals.
2. It had never worked for Kotlin, whose metadata annotations change with every added member, and
   nobody had noticed.
3. Whether an added member is safe depends on whether some framework looks at the member set. No
   comparison of bytecode can tell.
4. In a 15-iteration trial it saved about 12 s over patching bodies and swapping the rest.

Other tools compete on how often hot swapping works. This one competes on never being wrong.

## Consequences

- Measured on Paper 1.21.4: about 560 ms from the edit to the patched server, the Gradle compile
  included, of which about 65 ms are the redefinition.
- One risk remains: new code meets state that old code computed. A full swap is always available as
  the way back to certainty.
- The companion needs no ASM, and the agent needs no dependency at all.
