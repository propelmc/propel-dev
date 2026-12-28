package dev.propelmc.witness;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import io.papermc.paper.ban.BanListType;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Chest;
import org.bukkit.block.data.type.Bed;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MenuType;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Criteria;

/** Puts things into the server, its worlds and its players, and says what is left of them. */
final class Things {
    private static final Path OUTSIDE = Path.of("witness-outside/data.txt");
    private final Witness witness;
    private final NamespacedKey key = new NamespacedKey("witness", "key");

    Things(Witness witness) {
        this.witness = witness;
    }

    private static World world() {
        return Objects.requireNonNull(Bukkit.getWorld("world"));
    }

    // ── The server and its worlds ───────────────────────────────────────

    void prepare() {
        World world = world();
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.KEEP_INVENTORY, true);
        world.setGameRule(GameRules.SPAWN_MOBS, false); // A slime would hurt whoever is there the longest.
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, false);
        world.setTime(13_000);
        world.setStorm(true);
        world.getWorldBorder().setSize(5_000);
        world.setSpawnLocation(8, -60, 8);
        world.getPersistentDataContainer().set(key, PersistentDataType.STRING, "world");
        world.getChunkAt(0, 0).getPersistentDataContainer().set(key, PersistentDataType.STRING, "chunk");
        world.setChunkForceLoaded(20, 20, true);
        world.getBlockAt(0, -50, 0).setType(Material.GOLD_BLOCK);
        world.getBlockAt(1, -50, 0).setType(Material.CHEST);
        ((Chest) world.getBlockAt(1, -50, 0).getState(false)).getBlockInventory().addItem(new ItemStack(Material.DIAMOND, 7));
        world.spawn(new Location(world, 3.5, -60, 0.5), ArmorStand.class, stand -> {
            stand.getPersistentDataContainer().set(key, PersistentDataType.STRING, "stand");
            stand.setGravity(false);
        });
        world.spawn(new Location(world, 4.5, -60, 0.5), ArmorStand.class, stand -> stand.setPersistent(false));
        world.spawn(new Location(world, 5.5, -60, 0.5), Minecart.class);
        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        board.registerNewObjective("witness", Criteria.DUMMY, Component.text("Witness")).getScore("Somebody").setScore(5);
        board.registerNewTeam("witness").addEntry("Somebody");
        Bukkit.createBossBar(key, "Witness", BarColor.BLUE, BarStyle.SOLID);
        Bukkit.getOfflinePlayer("Somebody").setWhitelisted(true);
        Bukkit.getOfflinePlayer("Somebody").setOp(true);
        Bukkit.getBanList(BanListType.PROFILE).addBan(Bukkit.createProfile(new UUID(1, 1), "Banned"), "for the test", (Date) null, "witness");
        Bukkit.banIP(java.net.InetAddress.ofLiteral("203.0.113.7"));
        World arena = Bukkit.createWorld(new WorldCreator("arena"));
        arena.getBlockAt(0, -50, 0).setType(Material.GOLD_BLOCK);
        Bukkit.getWorlds().stream().filter(it -> it.getEnvironment() == World.Environment.NETHER).findFirst()
                .ifPresent(nether -> nether.getBlockAt(0, 100, 0).setType(Material.GOLD_BLOCK));
        witness.getConfig().set("kept", "yes");
        witness.saveConfig();
        try {
            Files.createDirectories(OUTSIDE.getParent());
            Files.writeString(OUTSIDE, "outside");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void look(String moment) {
        World world = world();
        say(moment, "time", world::getTime);
        say(moment, "storm", world::hasStorm);
        say(moment, "keepInventory", () -> world.getGameRuleValue(GameRules.KEEP_INVENTORY));
        say(moment, "border", () -> world.getWorldBorder().getSize());
        say(moment, "spawn", () -> at(world.getSpawnLocation()));
        say(moment, "difficulty", world::getDifficulty);
        say(moment, "worldData", () -> world.getPersistentDataContainer().get(key, PersistentDataType.STRING));
        say(moment, "chunkData", () -> world.getChunkAt(0, 0).getPersistentDataContainer().get(key, PersistentDataType.STRING));
        say(moment, "forceLoaded", () -> world.isChunkForceLoaded(20, 20));
        say(moment, "seed", world::getSeed);
        say(moment, "block", () -> world.getBlockAt(0, -50, 0).getType());
        say(moment, "chest", () -> items(((Chest) world.getBlockAt(1, -50, 0).getState(false)).getBlockInventory().getContents()));
        world.getChunkAt(0, 0).getEntities();
        say(moment, "stands", () -> world.getEntitiesByClass(ArmorStand.class).size());
        say(moment, "standData", () -> world.getEntitiesByClass(ArmorStand.class).stream()
                .map(stand -> stand.getPersistentDataContainer().get(key, PersistentDataType.STRING)).toList());
        say(moment, "carts", () -> world.getEntitiesByClass(Minecart.class).size());
        say(moment, "itemsOnTheGround", () -> world.getEntitiesByClass(Item.class).stream()
                .map(item -> item.getItemStack().getType() + "x" + item.getItemStack().getAmount()).sorted().toList());
        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        say(moment, "score", () -> Objects.requireNonNull(board.getObjective("witness")).getScore("Somebody").getScore());
        say(moment, "team", () -> Objects.requireNonNull(board.getTeam("witness")).getEntries());
        say(moment, "bossBar", () -> Bukkit.getBossBar(key) != null);
        say(moment, "whitelist", () -> Bukkit.getWhitelistedPlayers().size());
        say(moment, "ops", () -> Bukkit.getOperators().size());
        say(moment, "ipBans", () -> Bukkit.getIPBans().size());
        say(moment, "bans", () -> Bukkit.getBannedPlayers().size());
        say(moment, "arena", () -> {
            World arena = Bukkit.createWorld(new WorldCreator("arena"));
            return Objects.requireNonNull(arena).getBlockAt(0, -50, 0).getType();
        });
        say(moment, "nether", () -> Bukkit.getWorlds().stream()
                .filter(it -> it.getEnvironment() == World.Environment.NETHER).findFirst()
                .map(it -> it.getBlockAt(0, 100, 0).getType()));
        say(moment, "config", () -> witness.getConfig().get("kept"));
        say(moment, "outsideOfPlugins", () -> Files.exists(OUTSIDE));
    }

    // ── Players ─────────────────────────────────────────────────────────

    /** Each has something of their own going on, by their name. */
    void prepare(Player player) {
        World world = world();
        int x = 20 + 4 * (player.getName().charAt(0) - 'A');
        Location place = new Location(world, x + 0.5, -60, 0.5);
        player.teleport(place);
        player.setGameMode(GameMode.SURVIVAL);
        player.getInventory().clear();
        player.getInventory().addItem(new ItemStack(Material.APPLE, 3));
        player.getEnderChest().addItem(new ItemStack(Material.EMERALD, 4));
        player.setLevel(12);
        player.setHealth(15);
        player.setFoodLevel(14);
        player.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, PotionEffect.INFINITE_DURATION, 1));
        player.getPersistentDataContainer().set(key, PersistentDataType.STRING, player.getName());
        player.setStatistic(Statistic.JUMP, 77);
        player.setRespawnLocation(new Location(world, 1, -60, 1), true);
        player.addScoreboardTag("witness");
        switch (player.getName()) {
            case "Alice_rides" -> world.spawn(place, Minecart.class).addPassenger(player);
            case "Bob_carries" -> {
                player.getOpenInventory().setItem(1, new ItemStack(Material.STICK, 2));
                player.setItemOnCursor(new ItemStack(Material.DIAMOND, 5));
            }
            case "Carol_crafts" -> {
                var view = MenuType.CRAFTING.builder().checkReachable(false).build(player);
                player.openInventory(view);
                view.setItem(1, new ItemStack(Material.OAK_PLANKS, 6));
                player.setItemOnCursor(new ItemStack(Material.COAL, 5));
            }
            case "Dave_sleeps" -> {
                var foot = world.getBlockAt(x, -60, 0);
                for (Bed.Part part : new Bed.Part[] {Bed.Part.FOOT, Bed.Part.HEAD}) {
                    Bed bed = (Bed) Material.RED_BED.createBlockData();
                    bed.setPart(part);
                    (part == Bed.Part.FOOT ? foot : foot.getRelative(bed.getFacing())).setBlockData(bed, false);
                }
                player.sleep(foot.getRelative(((Bed) foot.getBlockData()).getFacing()).getLocation(), true);
            }
            case "Erin_boats", "Gina_shares" -> {
                var boat = world.spawn(place, org.bukkit.entity.boat.OakChestBoat.class);
                boat.getInventory().addItem(new ItemStack(Material.IRON_INGOT, 9));
                boat.addPassenger(player);
            }
            // Who comes with somebody else: of a vehicle with two, each server has to give one back.
            case "Hugo_joins" -> Objects.requireNonNull(Objects.requireNonNull(
                    Bukkit.getPlayerExact("Gina_shares")).getVehicle()).addPassenger(player);
            default -> {}
        }
    }

    void look(String when, Player player) {
        String moment = when + "." + player.getName();
        say(moment, "place", () -> at(player.getLocation()));
        say(moment, "gameMode", player::getGameMode);
        say(moment, "inventory", () -> items(player.getInventory().getContents()));
        say(moment, "enderChest", () -> items(player.getEnderChest().getContents()));
        say(moment, "cursor", () -> items(player.getItemOnCursor()));
        say(moment, "open", () -> player.getOpenInventory().getType());
        say(moment, "level", player::getLevel);
        say(moment, "health", player::getHealth);
        say(moment, "food", player::getFoodLevel);
        say(moment, "effects", () -> player.getActivePotionEffects().stream().map(it -> it.getType().getKey()).toList());
        say(moment, "data", () -> player.getPersistentDataContainer().get(key, PersistentDataType.STRING));
        say(moment, "jumps", () -> player.getStatistic(Statistic.JUMP));
        say(moment, "leftGame", () -> player.getStatistic(Statistic.LEAVE_GAME));
        say(moment, "respawn", () -> at(player.getRespawnLocation(false)));
        say(moment, "tags", player::getScoreboardTags);
        say(moment, "sleeps", player::isSleeping);
        say(moment, "vehicle", () -> {
            Entity vehicle = player.getVehicle();
            if (vehicle == null) return "none";
            return vehicle.getType() + (vehicle instanceof org.bukkit.inventory.InventoryHolder holder
                    ? " with " + items(holder.getInventory().getContents()) : "");
        });
        say(moment, "vehiclesNearby", () -> count(player.getWorld().getNearbyEntities(player.getLocation(), 1.9, 3, 1.9)));
    }

    private static long count(Collection<Entity> entities) {
        return entities.stream().filter(Vehicle.class::isInstance).count();
    }

    private void say(String moment, String what, Supplier<?> value) {
        witness.say(moment + "." + what, value);
    }

    private static String at(Location place) {
        if (place == null) return "nowhere";
        return "%s %.1f %.1f %.1f".formatted(place.getWorld().getName(), place.getX(), place.getY(), place.getZ());
    }

    private static String items(ItemStack... items) {
        return Arrays.stream(items).filter(it -> it != null && !it.isEmpty())
                .map(it -> it.getType() + "x" + it.getAmount()).collect(Collectors.joining(", ", "[", "]"));
    }
}
