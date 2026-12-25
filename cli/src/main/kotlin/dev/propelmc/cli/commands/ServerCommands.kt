package dev.propelmc.cli.commands

/**
 * What a server answers itself, before it has any plugin. If a plugin declares one of these as
 * well, either the server's stays (`restart`), or it is gone, from the console too (`stop`).
 */
internal object ServerCommands {
  /** Minecraft's, of 1.20.4, 1.21.11 and 26.3: `net.minecraft.data.Main --reports` lists them. */
  private const val MINECRAFTS =
      "advancement attribute ban ban-ip banlist bossbar clear clone compute damage " +
          "data datapack debug defaultgamemode deop dialog difficulty effect enchant " +
          "execute experience fetchprofile fill fillbiome forceload function gamemode " +
          "gamerule give help item jfr kick kill list locate loot me msg op pardon " +
          "pardon-ip particle perf place playsound posteffect publish random recipe " +
          "reload return ride rotate save-all save-off save-on say schedule scoreboard " +
          "seed setblock setidletimeout setworldspawn spawnpoint spectate spreadplayers " +
          "stop stopsound stopwatch summon swing tag team teammsg teleport tell tellraw " +
          "test tick time title tm tp transfer trigger unpublish version w waypoint " +
          "weather whitelist worldborder xp"

  /** What Bukkit, Spigot and Paper add. */
  private const val PAPERS =
      "about callback mspt paper pl plugins restart rl spigot timings tps ver"

  val ALL: Set<String> = "$MINECRAFTS $PAPERS".split(' ').toSet()
}
