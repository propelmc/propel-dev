package dev.propelmc.witness;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Notes what a plugin finds in its server, as "moment.what = value", and logs all of it after
 * "look". compare.mjs has that done in a plain server, in 'propel dev' and in a box, and compares.
 */
public class Witness extends JavaPlugin implements Listener {
    private final Path marks = Path.of("plugins/Witness/marks");

    /** All of its notes, from one start to the next: nobody has the log of a server that is gone. */
    private final Path notes = Path.of("plugins/Witness/notes.txt");
    private final Things things = new Things(this);
    private long ticks;

    /** Whether everything was put into this server. Propel starts others, for its snapshots. */
    private volatile boolean isPrepared;

    @Override
    public void onLoad() {
        say("load.worlds", () -> worlds().isEmpty() ? "none" : "some");
        say("load.isPrimaryThread", Bukkit::isPrimaryThread);
        say("load.contextClassLoader", () -> kindOf(Thread.currentThread().getContextClassLoader()));
    }

    @Override
    public void onEnable() {
        say("enable.worlds", this::worlds);
        say("enable.firstWorld", () -> Bukkit.getWorlds().getFirst().getName());
        say("enable.isStopping", Bukkit::isStopping);
        say("enable.isPrimaryThread", Bukkit::isPrimaryThread);
        say("enable.contextClassLoader", () -> kindOf(Thread.currentThread().getContextClassLoader()));
        say("enable.players", () -> Bukkit.getOnlinePlayers().size());
        say("enable.dataFolder", this::getDataFolder);
        say("enable.worldContainer", Bukkit::getWorldContainer);
        say("enable.offlinePlayers", () -> Bukkit.getOfflinePlayers().length);
        say("enable.nameOfOffline", () -> Arrays.stream(Bukkit.getOfflinePlayers()).map(OfflinePlayer::getName).sorted().toList());
        say("enable.isCached", () -> Bukkit.getOfflinePlayerIfCached("Alice_rides") != null);
        say("enable.permissionOfOps", () -> Bukkit.getPluginManager().getDefaultPermissions(true).size() > 0);
        // What a database and many a library do to put their files in order.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> mark("shutdown hook ran")));
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, () -> ticks++, 0, 1);
    }

    @Override
    public void onDisable() {
        say("disable.isStopping", Bukkit::isStopping);
        say("disable.isPrimaryThread", Bukkit::isPrimaryThread);
        say("disable.worlds", this::worlds);
        for (Player player : players()) things.look("disable", player);
        mark("disabled");
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        say("serverLoad.type", event::getType);
        say("serverLoad.ticksBefore", () -> ticks);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        say("join." + player.getName() + ".hasPlayedBefore", player::hasPlayedBefore);
        say("join." + player.getName() + ".isTransferred", player::isTransferred);
        say("join." + player.getName() + ".message", () -> event.joinMessage() != null);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        switch (args.length == 0 ? "" : args[0]) {
            case "prepare" -> {
                things.prepare();
                isPrepared = true;
                say("prepared", () -> true);
            }
            case "players" -> players().forEach(things::prepare);
            case "look" -> {
                things.look("look");
                for (String mark : List.of("disabled", "async task ended", "shutdown hook ran")) {
                    say("look.lastTime." + mark, () -> Files.exists(marks.resolve(mark)));
                }
                players().forEach(player -> things.look("look", player));
                say("looked", () -> true);
                logNotes();
            }
            // Right before the stop, as it has to be on its way then.
            case "task" -> Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    return;
                }
                mark("async task ended");
            });
            default -> {
                return false;
            }
        }
        getLogger().info("WITNESS done with " + args[0]);
        return true;
    }

    void say(String what, Supplier<?> value) {
        String said;
        try {
            said = Objects.toString(value.get());
        } catch (RuntimeException | LinkageError e) {
            said = "threw " + e;
        }
        try {
            Files.createDirectories(notes.getParent());
            Files.writeString(notes, what + " = " + said.replace('\n', ' ') + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void logNotes() {
        try {
            for (String line : Files.readAllLines(notes)) getLogger().info("WITNESS " + line);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Player> players() {
        return Bukkit.getOnlinePlayers().stream()
                .map(Player.class::cast)
                .sorted((a, b) -> a.getName().compareTo(b.getName()))
                .toList();
    }

    private String worlds() {
        return Bukkit.getWorlds().stream().map(World::getName).collect(Collectors.joining(", "));
    }

    private String kindOf(ClassLoader loader) {
        return loader == getClassLoader() ? "the plugin's" : loader == null ? "none" : "the server's";
    }

    private void mark(String name) {
        if (!isPrepared) return;
        try {
            Files.createDirectories(marks);
            Files.writeString(marks.resolve(name), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
