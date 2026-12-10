package com.strudsen.rtp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;

public class StrudsRTP extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    // 10,000 to 100,000 blocks from spawn (clamped automatically if WorldBorder is smaller)
    private static final int MIN_RADIUS = 10_000;
    private static final int MAX_RADIUS = 100_000;
    private static final int MAX_ATTEMPTS = 24;
    private static final int BATCH_SIZE = 4;
    private static final int CACHE_TARGET_PER_WORLD = 4;

    private final Queue<UUID> rtpQueue = new LinkedList<>();
    private final Set<UUID> teleporting = new HashSet<>();
    private final Map<World.Environment, ConcurrentLinkedQueue<Location>> preloadedSpots = new ConcurrentHashMap<>();
    private final Set<World.Environment> refillingCache = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        if (getCommand("rtp") != null) {
            getCommand("rtp").setExecutor(this);
            getCommand("rtp").setTabCompleter(this);
        }
        if (getCommand("rtpqueue") != null) {
            getCommand("rtpqueue").setExecutor(this);
            getCommand("rtpqueue").setTabCompleter(this);
        }
        getServer().getPluginManager().registerEvents(this, this);

        // Pre-warm safe locations for Overworld, Nether, and End so /rtp is instant
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (World.Environment env : List.of(World.Environment.NORMAL, World.Environment.NETHER, World.Environment.THE_END)) {
                refillCacheAsync(env);
            }
        }, 40L);

        // Action bar status reminder every second for queued players
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            Iterator<UUID> it = rtpQueue.iterator();
            while (it.hasNext()) {
                Player p = Bukkit.getPlayer(it.next());
                if (p == null || !p.isOnline()) {
                    it.remove();
                    continue;
                }
                p.sendActionBar(Component.text("Searching for player in RTP Queue... ", NamedTextColor.YELLOW)
                        .append(Component.text("(/rtpqueue to leave)", NamedTextColor.GRAY)));
            }
        }, 20L, 20L);

        getLogger().info("StrudsRTP enabled! /rtp [overworld|nether|end] (10k-100k) with instant pre-cache active.");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("Only players can use RTP commands.", NamedTextColor.RED));
            return true;
        }

        String cmd = command.getName().toLowerCase(Locale.ROOT);

        if (cmd.equals("rtp")) {
            World.Environment targetEnv = World.Environment.NORMAL;
            if (args.length >= 1) {
                switch (args[0].toLowerCase(Locale.ROOT)) {
                    case "nether", "hell" -> targetEnv = World.Environment.NETHER;
                    case "end", "the_end", "theend" -> targetEnv = World.Environment.THE_END;
                    case "overworld", "normal", "world" -> targetEnv = World.Environment.NORMAL;
                    default -> {
                        player.sendMessage(Component.text("Usage: /rtp [overworld|nether|end]", NamedTextColor.YELLOW));
                        return true;
                    }
                }
            }
            handleSoloRtp(player, targetEnv);
            return true;
        }

        if (cmd.equals("rtpqueue")) {
            handleQueueRtp(player);
            return true;
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (command.getName().equalsIgnoreCase("rtp") && args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> options = new ArrayList<>();
            for (String opt : List.of("overworld", "nether", "end")) {
                if (opt.startsWith(prefix)) options.add(opt);
            }
            return options;
        }
        return List.of();
    }

    private void handleSoloRtp(Player player, World.Environment env) {
        if (teleporting.contains(player.getUniqueId())) {
            player.sendMessage(Component.text("Already finding a safe location for you...", NamedTextColor.YELLOW));
            return;
        }

        World world = getWorldForEnvironment(player, env);
        if (world == null) {
            player.sendMessage(Component.text("That dimension is not enabled on this server!", NamedTextColor.RED));
            return;
        }

        rtpQueue.remove(player.getUniqueId());
        String dimLabel = formatDimensionName(env);

        // Fast-path: pop a pre-cached safe location immediately if available
        Location cached = pollValidCachedLocation(world, env);
        if (cached != null) {
            refillCacheAsync(env);
            player.teleportAsync(cached).thenAccept(success -> {
                if (success) {
                    player.playSound(cached, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                    player.sendMessage(Component.text("Randomly teleported in ", NamedTextColor.GREEN)
                            .append(Component.text(dimLabel, NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD))
                            .append(Component.text("!", NamedTextColor.GREEN)));
                }
            });
            return;
        }

        teleporting.add(player.getUniqueId());
        player.sendMessage(Component.text("Searching for a safe location in " + dimLabel + "...", NamedTextColor.AQUA));

        findSafeLocationFastAsync(world, 0).thenAccept(loc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(player.getUniqueId());
                refillCacheAsync(env);
                if (!player.isOnline()) return;

                if (loc == null) {
                    player.sendMessage(Component.text("Could not find a safe spot in " + dimLabel + ". Run /rtp again!", NamedTextColor.RED));
                    return;
                }

                player.teleportAsync(loc).thenAccept(success -> {
                    if (success) {
                        player.playSound(loc, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                        player.sendMessage(Component.text("Randomly teleported in ", NamedTextColor.GREEN)
                                .append(Component.text(dimLabel, NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD))
                                .append(Component.text("!", NamedTextColor.GREEN)));
                    }
                });
            });
        });
    }

    private void handleQueueRtp(Player player) {
        UUID uuid = player.getUniqueId();

        if (teleporting.contains(uuid)) {
            player.sendMessage(Component.text("You are currently teleporting!", NamedTextColor.YELLOW));
            return;
        }

        if (rtpQueue.remove(uuid)) {
            player.sendMessage(Component.text("You left the RTP Queue.", NamedTextColor.RED));
            player.sendActionBar(Component.empty());
            return;
        }

        while (!rtpQueue.isEmpty() && Bukkit.getPlayer(rtpQueue.peek()) == null) {
            rtpQueue.poll();
        }

        if (!rtpQueue.isEmpty()) {
            UUID partnerId = rtpQueue.poll();
            Player partner = Bukkit.getPlayer(partnerId);

            if (partner != null && partner.isOnline() && !partner.equals(player)) {
                startPairTeleport(partner, player);
                return;
            }
        }

        rtpQueue.add(uuid);
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
        player.sendMessage(Component.text("Joined the RTP Queue! ", NamedTextColor.GREEN)
                .append(Component.text("Searching for another player...", NamedTextColor.YELLOW)));
    }

    private void startPairTeleport(Player p1, Player p2) {
        teleporting.add(p1.getUniqueId());
        teleporting.add(p2.getUniqueId());

        Component matchMsg = Component.text("Match found! ", NamedTextColor.GREEN, TextDecoration.BOLD)
                .append(Component.text("Teleporting ", NamedTextColor.YELLOW))
                .append(Component.text(p1.getName(), NamedTextColor.AQUA))
                .append(Component.text(" & ", NamedTextColor.YELLOW))
                .append(Component.text(p2.getName(), NamedTextColor.AQUA))
                .append(Component.text(" together far from spawn...", NamedTextColor.YELLOW));

        p1.sendMessage(matchMsg);
        p2.sendMessage(matchMsg);

        World world = getWorldForEnvironment(p1, World.Environment.NORMAL);
        Location cached = pollValidCachedLocation(world, World.Environment.NORMAL);
        CompletableFuture<Location> locFuture = (cached != null)
                ? CompletableFuture.completedFuture(cached)
                : findSafeLocationFastAsync(world, 0);

        locFuture.thenAccept(baseLoc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(p1.getUniqueId());
                teleporting.remove(p2.getUniqueId());
                refillCacheAsync(World.Environment.NORMAL);

                if (!p1.isOnline() || !p2.isOnline()) {
                    if (p1.isOnline()) p1.sendMessage(Component.text("Your queue partner disconnected.", NamedTextColor.RED));
                    if (p2.isOnline()) p2.sendMessage(Component.text("Your queue partner disconnected.", NamedTextColor.RED));
                    return;
                }

                if (baseLoc == null) {
                    Component fail = Component.text("Failed to find safe terrain. Please run /rtpqueue again!", NamedTextColor.RED);
                    p1.sendMessage(fail);
                    p2.sendMessage(fail);
                    return;
                }

                Location loc1 = baseLoc.clone().add(-2.0, 0, 0);
                loc1.setYaw(-90f);

                Location loc2 = baseLoc.clone().add(2.0, 0, 0);
                loc2.setYaw(90f);

                int y1 = world.getHighestBlockYAt(loc1.getBlockX(), loc1.getBlockZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES);
                int y2 = world.getHighestBlockYAt(loc2.getBlockX(), loc2.getBlockZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES);
                loc1.setY((y1 > world.getMinHeight() + 1 && world.getBlockAt(loc1.getBlockX(), y1, loc1.getBlockZ()).getType().isSolid()) ? y1 + 1.0 : baseLoc.getY());
                loc2.setY((y2 > world.getMinHeight() + 1 && world.getBlockAt(loc2.getBlockX(), y2, loc2.getBlockZ()).getType().isSolid()) ? y2 + 1.0 : baseLoc.getY());

                p1.teleportAsync(loc1);
                p2.teleportAsync(loc2);

                Title title = Title.title(
                        Component.text("RTP QUEUE MATCHED!", NamedTextColor.GOLD, TextDecoration.BOLD),
                        Component.text(p1.getName() + " vs " + p2.getName(), NamedTextColor.YELLOW),
                        Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(2), Duration.ofMillis(500))
                );

                p1.showTitle(title);
                p2.showTitle(title);
                p1.playSound(loc1, Sound.ENTITY_ENDER_DRAGON_GROWL, 0.7f, 1.2f);
                p2.playSound(loc2, Sound.ENTITY_ENDER_DRAGON_GROWL, 0.7f, 1.2f);

                p1.sendMessage(Component.text("Teleported together to a random location!", NamedTextColor.GREEN));
                p2.sendMessage(Component.text("Teleported together to a random location!", NamedTextColor.GREEN));
            });
        });
    }

    // ==================== BACKGROUND PRE-CACHE & PARALLEL ASYNC SEARCH ====================

    private Location pollValidCachedLocation(World world, World.Environment env) {
        ConcurrentLinkedQueue<Location> queue = preloadedSpots.get(env);
        if (queue == null) return null;
        Location loc;
        while ((loc = queue.poll()) != null) {
            if (loc.getWorld() != null && loc.getWorld().equals(world) && world.getWorldBorder().isInside(loc)) {
                return loc;
            }
        }
        return null;
    }

    private void refillCacheAsync(World.Environment env) {
        ConcurrentLinkedQueue<Location> queue = preloadedSpots.computeIfAbsent(env, k -> new ConcurrentLinkedQueue<>());
        if (queue.size() >= CACHE_TARGET_PER_WORLD) return;
        if (!refillingCache.add(env)) return;

        World world = getWorldForEnvironment(null, env);
        if (world == null) {
            refillingCache.remove(env);
            return;
        }

        findSafeLocationFastAsync(world, 0).thenAccept(loc -> {
            refillingCache.remove(env);
            if (loc != null) {
                queue.offer(loc);
                if (queue.size() < CACHE_TARGET_PER_WORLD) {
                    Bukkit.getScheduler().runTaskLater(this, () -> refillCacheAsync(env), 20L);
                }
            }
        });
    }

    private World getWorldForEnvironment(Player player, World.Environment env) {
        if (player != null && player.getWorld().getEnvironment() == env) {
            return player.getWorld();
        }
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == env) return w;
        }
        return env == World.Environment.NORMAL ? Bukkit.getWorlds().get(0) : null;
    }

    private String formatDimensionName(World.Environment env) {
        return switch (env) {
            case NETHER -> "The Nether";
            case THE_END -> "The End";
            default -> "The Overworld";
        };
    }

    /**
     * Loads BATCH_SIZE random chunks in parallel per round so safe terrain is found up to 4x faster.
     */
    private CompletableFuture<Location> findSafeLocationFastAsync(World world, int attemptsSoFar) {
        if (attemptsSoFar >= MAX_ATTEMPTS) {
            return CompletableFuture.completedFuture(null);
        }

        int batch = Math.min(BATCH_SIZE, MAX_ATTEMPTS - attemptsSoFar);
        List<CompletableFuture<Location>> futures = new ArrayList<>(batch);

        for (int i = 0; i < batch; i++) {
            int[] coords = pickRandomCoords(world);
            int x = coords[0];
            int z = coords[1];
            futures.add(world.getChunkAtAsync(x >> 4, z >> 4, true)
                    .thenApply(chunk -> checkChunkSafety(world, chunk, x, z)));
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).thenCompose(ignored -> {
            for (CompletableFuture<Location> f : futures) {
                Location found = f.join();
                if (found != null) {
                    return CompletableFuture.completedFuture(found);
                }
            }
            return findSafeLocationFastAsync(world, attemptsSoFar + batch);
        });
    }

    private int[] pickRandomCoords(World world) {
        ThreadLocalRandom rand = ThreadLocalRandom.current();
        double halfBorder = (world.getWorldBorder().getSize() / 2.0) - 64.0;
        int effectiveMax = (int) Math.min(MAX_RADIUS, Math.max(1_000, halfBorder));
        int effectiveMin = Math.min(MIN_RADIUS, Math.max(100, effectiveMax / 2));

        // Pick a point outside the MIN_RADIUS square (at least one axis >= effectiveMin)
        int distX = rand.nextInt(effectiveMin, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);
        int distZ = rand.nextInt(0, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);
        if (rand.nextBoolean()) {
            int tmp = distX;
            distX = distZ;
            distZ = tmp;
        }
        return new int[]{distX, distZ};
    }

    private Location checkChunkSafety(World world, Chunk chunk, int x, int z) {
        World.Environment env = world.getEnvironment();

        // Nether: scan below the bedrock roof (y = 32 to 118) for solid ground + 2 air blocks
        if (env == World.Environment.NETHER) {
            for (int y = 118; y >= 32; y--) {
                Block ground = world.getBlockAt(x, y, z);
                if (!ground.getType().isSolid() || ground.getType() == Material.BEDROCK || isUnsafeBlock(ground.getType())) {
                    continue;
                }
                Block feet = world.getBlockAt(x, y + 1, z);
                Block head = world.getBlockAt(x, y + 2, z);
                if (isAirOrSafePassable(feet) && isAirOrSafePassable(head)) {
                    return new Location(world, x + 0.5, y + 1.0, z + 0.5);
                }
            }
            return null;
        }

        // Overworld & End: use MOTION_BLOCKING_NO_LEAVES and scan down to real solid ground
        int highestY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        int minSafeY = (env == World.Environment.THE_END) ? 40 : (world.getMinHeight() + 2);
        if (highestY < minSafeY || highestY >= world.getMaxHeight() - 3) {
            return null;
        }

        // Walk down past any non-solid, liquid, or leaf blocks so players never spawn in the sky
        int groundY = highestY;
        while (groundY >= minSafeY) {
            Material mat = world.getBlockAt(x, groundY, z).getType();
            if (mat.isSolid() && !mat.name().endsWith("_LEAVES")) {
                break;
            }
            groundY--;
        }
        if (groundY < minSafeY) {
            return null;
        }

        Block ground = world.getBlockAt(x, groundY, z);
        Block feet = world.getBlockAt(x, groundY + 1, z);
        Block head = world.getBlockAt(x, groundY + 2, z);

        if (!ground.getType().isSolid()) return null;
        if (isUnsafeBlock(ground.getType())) return null;
        if (!isAirOrSafePassable(feet) || !isAirOrSafePassable(head)) return null;

        // Extra End void protection: ensure at least 1 solid block directly beneath ground (not a 1-block overhang)
        if (env == World.Environment.THE_END && !world.getBlockAt(x, groundY - 1, z).getType().isSolid()) {
            return null;
        }

        return new Location(world, x + 0.5, groundY + 1.0, z + 0.5);
    }

    private boolean isAirOrSafePassable(Block block) {
        return block.isPassable() && !block.isLiquid() && !isUnsafeBlock(block.getType());
    }

    private boolean isUnsafeBlock(Material type) {
        return switch (type) {
            case LAVA, WATER, MAGMA_BLOCK, CACTUS, FIRE, SOUL_FIRE, CAMPFIRE, SOUL_CAMPFIRE, POWDER_SNOW, SWEET_BERRY_BUSH -> true;
            default -> false;
        };
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        rtpQueue.remove(uuid);
        teleporting.remove(uuid);
    }
}
