# The same as a normal server?

`node compare.mjs` (after `npm install`, and `./gradlew :cli:shadowJar` in the repository) takes one small plugin, the
`witness`, through the same steps in a plain Paper server, in `propel dev` and in a box:

1. The plugin puts things into the server, its worlds, and five players: a block, a scoreboard, an item on a cursor.
2. The server restarts: `stop` and a start, a `propel dev reload`, or a box that is saved and started again.
   One more player, with an older Minecraft, joins again the moment that anything answers.
3. The players join again, and the plugin notes what is left, and what it was told as it stopped and started.

What differs from the plain server is a bug of ours, unless [`known.mjs`](known.mjs) has a reason for it.

It takes Java 25 (`COMPARE_JAVA` names it, if it isn't found), Node 22 and a running Propel, and about a minute for each
place. `node compare.mjs dev-native` looks at native mode, and `PROPEL_BOX` names another build of Box.
