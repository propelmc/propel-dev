# Architecture decision records

These four decisions were made in PaperPlane, the tool Propel Dev grew out of. They are kept under
their original numbers because the code they explain was carried over. Each has been amended to say
what still holds here; the gaps in the numbering are decisions that did not survive the move.

| ADR | Decision |
|---|---|
| [0001](0001-companion-as-host.md) | The companion hosts the plugin; Paper never loads it |
| [0004](0004-socket-transport.md) | The CLI and the companion talk NDJSON over one TCP connection |
| [0005](0005-instant-fast-lane.md) | Method bodies are patched in place, and nothing else |
| [0007](0007-world-refresh-primitive.md) | The dev world is a secondary world, reloaded before the plugin |
