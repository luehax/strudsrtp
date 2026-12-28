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

    // 25k x 25k world border (-12,500 to +12,500), with a 100-block safety buffer inside the border
    private static final int MIN_RADIUS = 500;
    private static final int MAX_RADIUS = 12_400;
    private static final int MAX_ATTEMPTS = 40;
    private static final int CACHE_TARGET_OVERWORLD = 10;
    private static final int CACHE_TARGET_OTHER = 5;
    private static final long REFILL_DELAY_AFTER_TP_TICKS = 60L; // Wait 3s after teleport so player chunks stream first
    private static final long REFILL_STEP_TICKS = 60L;           // Gentle 1-chunk-at-a-time background refill

    // Interior chunk offsets checked inside a single loaded chunk (kept within 4..11 so ±3 never crosses a chunk border!)
    private static final int[][] INTERIOR_OFFSETS = {
            {0, 0}, {3, 3}, {-3, -3}, {3, -3}, {-3, 3}
    };

    // ==================== STRICT SAFE-BLOCK WHITELISTS PER DIMENSION ====================
    private static final Set<Material> OVERWORLD_SAFE_GROUND = EnumSet.of(
            Material.GRASS_BLOCK,
            Material.DIRT,
            Material.COARSE_DIRT,
            Material.PODZOL,
            Material.MYCELIUM,
            Material.ROOTED_DIRT,
            Material.MUD,
            Material.CLAY,
            Material.SAND,
            Material.RED_SAND,
            Material.GRAVEL,
            Material.STONE,
            Material.DEEPSLATE,
            Material.ANDESITE,
            Material.DIORITE,
            Material.GRANITE,
            Material.TUFF,
            Material.CALCITE,
            Material.SANDSTONE,
            Material.RED_SANDSTONE,
            Material.TERRACOTTA,
            Material.WHITE_TERRACOTTA,
            Material.ORANGE_TERRACOTTA,
            Material.MAGENTA_TERRACOTTA,
            Material.LIGHT_BLUE_TERRACOTTA,
            Material.YELLOW_TERRACOTTA,
            Material.LIME_TERRACOTTA,
            Material.PINK_TERRACOTTA,
            Material.GRAY_TERRACOTTA,
            Material.LIGHT_GRAY_TERRACOTTA,
            Material.CYAN_TERRACOTTA,
            Material.PURPLE_TERRACOTTA,
            Material.BLUE_TERRACOTTA,
            Material.BROWN_TERRACOTTA,
            Material.GREEN_TERRACOTTA,
            Material.RED_TERRACOTTA,
            Material.BLACK_TERRACOTTA,
            Material.SNOW_BLOCK,
            Material.PACKED_ICE,
            Material.BLUE_ICE,
            Material.MOSS_BLOCK,
            Material.DRIPSTONE_BLOCK
    );

    private static final Set<Material> NETHER_SAFE_GROUND = EnumSet.of(
            Material.NETHERRACK,
            Material.CRIMSON_NYLIUM,
            Material.WARPED_NYLIUM,
            Material.SOUL_SAND,
            Material.SOUL_SOIL,
            Material.BASALT,
            Material.SMOOTH_BASALT,
            Material.BLACKSTONE,
            Material.GILDED_BLACKSTONE,
            Material.NETHER_BRICKS,
            Material.GRAVEL,
            Material.NETHER_QUARTZ_ORE,
            Material.NETHER_GOLD_ORE
    );

    private static final Set<Material> END_SAFE_GROUND = EnumSet.of(
            Material.END_STONE,
            Material.END_STONE_BRICKS,
            Material.OBSIDIAN,
            Material.PURPUR_BLOCK,
            Material.PURPUR_PILLAR
    );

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

        // Stagger pre-warming across dimensions so startup never spikes chunk worker threads
        Bukkit.getScheduler().runTaskLater(this, () -> refillCacheAsync(World.Environment.NORMAL), 60L);
        Bukkit.getScheduler().runTaskLater(this, () -> refillCacheAsync(World.Environment.NETHER), 160L);
        Bukkit.getScheduler().runTaskLater(this, () -> refillCacheAsync(World.Environment.THE_END), 260L);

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

        getLogger().info("StrudsRTP enabled! Zero-lag async single-chunk RTP & strict safe-block whitelists active for Overworld, Nether, and End.");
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

        // Fast-path: pop a pre-cached safe location immediately (delay refill by 3s so player chunks load smoothly!)
        Location cached = pollValidCachedLocation(world, env);
        if (cached != null) {
            teleporting.add(player.getUniqueId());
            world.getChunkAtAsync(cached.getBlockX() >> 4, cached.getBlockZ() >> 4, true).thenAccept(chunk -> {
                Bukkit.getScheduler().runTask(this, () -> {
                    teleporting.remove(player.getUniqueId());
                    scheduleRefillCache(env, REFILL_DELAY_AFTER_TP_TICKS);
                    if (!player.isOnline()) return;

                    Location verified = checkChunkSafety(world, chunk, cached.getBlockX(), cached.getBlockZ());
                    Location dest = (verified != null) ? verified : cached;
                    player.teleportAsync(dest).thenAccept(success -> {
                        if (Boolean.TRUE.equals(success) && player.isOnline()) {
                            player.playSound(dest, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                            player.sendMessage(Component.text("Randomly teleported in ", NamedTextColor.GREEN)
                                    .append(Component.text(dimLabel, NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD))
                                    .append(Component.text("!", NamedTextColor.GREEN)));
                        }
                    });
                });
            });
            return;
        }

        teleporting.add(player.getUniqueId());
        player.sendMessage(Component.text("Searching for a safe location in " + dimLabel + "...", NamedTextColor.AQUA));

        findSafeLocationAsync(world, 0, true).thenAccept(loc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(player.getUniqueId());
                scheduleRefillCache(env, REFILL_DELAY_AFTER_TP_TICKS);
                if (!player.isOnline()) return;

                if (loc == null) {
                    player.sendMessage(Component.text("Could not find a safe spot in " + dimLabel + ". Run /rtp again!", NamedTextColor.RED));
                    return;
                }

                player.teleportAsync(loc).thenAccept(success -> {
                    if (Boolean.TRUE.equals(success) && player.isOnline()) {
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
        if (world == null) {
            teleporting.remove(p1.getUniqueId());
            teleporting.remove(p2.getUniqueId());
            return;
        }

        Location cached = pollValidCachedLocation(world, World.Environment.NORMAL);
        CompletableFuture<Location> locFuture = (cached != null)
                ? world.getChunkAtAsync(cached.getBlockX() >> 4, cached.getBlockZ() >> 4, true).thenApply(c -> {
                    Location rechecked = checkChunkSafety(world, c, cached.getBlockX(), cached.getBlockZ());
                    return rechecked != null ? rechecked : cached;
                })
                : findSafeLocationAsync(world, 0, true);

        locFuture.thenAccept(baseLoc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(p1.getUniqueId());
                teleporting.remove(p2.getUniqueId());
                scheduleRefillCache(World.Environment.NORMAL, REFILL_DELAY_AFTER_TP_TICKS);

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

                // Chunk is already loaded asynchronously and baseLoc is inside chunk-local 4..11, so ±2 never crosses chunks!
                Location loc1 = findNearbySafeOffset(world, baseLoc, -2, 0);
                loc1.setYaw(-90f);

                Location loc2 = findNearbySafeOffset(world, baseLoc, 2, 0);
                loc2.setYaw(90f);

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

    private Location findNearbySafeOffset(World world, Location baseLoc, int dx, int dz) {
        int tx = baseLoc.getBlockX() + dx;
        int tz = baseLoc.getBlockZ() + dz;
        // Safety guard: never touch a neighboring chunk synchronously
        if ((tx >> 4) != (baseLoc.getBlockX() >> 4) || (tz >> 4) != (baseLoc.getBlockZ() >> 4)) {
            return baseLoc.clone();
        }
        Location candidate = checkColumnSafety(world, tx, tz);
        return candidate != null ? candidate : baseLoc.clone();
    }

    // ==================== BACKGROUND PRE-CACHE & ZERO-LAG ASYNC SEARCH ====================

    private int getCacheTarget(World.Environment env) {
        return env == World.Environment.NORMAL ? CACHE_TARGET_OVERWORLD : CACHE_TARGET_OTHER;
    }

    private void scheduleRefillCache(World.Environment env, long delayTicks) {
        if (!isEnabled()) return;
        Bukkit.getScheduler().runTaskLater(this, () -> refillCacheAsync(env), delayTicks);
    }

    private Location pollValidCachedLocation(World world, World.Environment env) {
        ConcurrentLinkedQueue<Location> queue = preloadedSpots.get(env);
        if (queue == null || world == null) return null;
        Location loc;
        while ((loc = queue.poll()) != null) {
            if (loc.getWorld() != null && loc.getWorld().equals(world) && world.getWorldBorder().isInside(loc)) {
                int cx = loc.getBlockX() >> 4;
                int cz = loc.getBlockZ() >> 4;
                if (world.isChunkLoaded(cx, cz)) {
                    Location rechecked = checkColumnSafety(world, loc.getBlockX(), loc.getBlockZ());
                    if (rechecked != null) return rechecked;
                } else {
                    return loc;
                }
            }
        }
        return null;
    }

    private void refillCacheAsync(World.Environment env) {
        if (!isEnabled()) return;
        ConcurrentLinkedQueue<Location> queue = preloadedSpots.computeIfAbsent(env, k -> new ConcurrentLinkedQueue<>());
        int targetSize = getCacheTarget(env);
        if (queue.size() >= targetSize) return;
        if (!refillingCache.add(env)) return;

        // Pause background pre-warming if the server is momentarily under heavy load
        if (Bukkit.getTPS()[0] < 18.0) {
            refillingCache.remove(env);
            scheduleRefillCache(env, 100L);
            return;
        }

        World world = getWorldForEnvironment(null, env);
        if (world == null) {
            refillingCache.remove(env);
            return;
        }

        findSafeLocationAsync(world, 0, false).thenAccept(loc -> {
            refillingCache.remove(env);
            if (loc != null) {
                queue.offer(loc);
            }
            if (isEnabled() && queue.size() < targetSize) {
                scheduleRefillCache(env, REFILL_STEP_TICKS);
            }
        });
    }

    private boolean isDuelOrVoidWorld(World w) {
        if (w == null) return true;
        String name = w.getName().toLowerCase(Locale.ROOT);
        return name.equals("struds_duels") || name.contains("duel");
    }

    private World getWorldForEnvironment(Player player, World.Environment env) {
        if (player != null && player.getWorld().getEnvironment() == env && !isDuelOrVoidWorld(player.getWorld())) {
            return player.getWorld();
        }
        if (env == World.Environment.NORMAL) {
            World main = Bukkit.getWorld("world");
            if (main != null && !isDuelOrVoidWorld(main)) return main;
        }
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == env && !isDuelOrVoidWorld(w)) return w;
        }
        return null;
    }

    private String formatDimensionName(World.Environment env) {
        return switch (env) {
            case NETHER -> "The Nether";
            case THE_END -> "The End";
            default -> "The Overworld";
        };
    }

    /**
     * Loads 1 chunk at a time asynchronously (prevents Paper chunk-worker storms!) and inspects
     * multiple interior columns inside that single chunk so safe terrain is found fast with 0 lag.
     */
    private CompletableFuture<Location> findSafeLocationAsync(World world, int attemptsSoFar, boolean preferGenerated) {
        if (attemptsSoFar >= MAX_ATTEMPTS) {
            return CompletableFuture.completedFuture(null);
        }

        int[] coords = pickRandomCoords(world, preferGenerated && attemptsSoFar < 6);
        int x = coords[0];
        int z = coords[1];

        return world.getChunkAtAsync(x >> 4, z >> 4, true).thenCompose(chunk -> {
            Location found = checkChunkSafety(world, chunk, x, z);
            if (found != null) {
                return CompletableFuture.completedFuture(found);
            }
            return findSafeLocationAsync(world, attemptsSoFar + 1, preferGenerated);
        });
    }

    private int[] pickRandomCoords(World world, boolean preferGenerated) {
        ThreadLocalRandom rand = ThreadLocalRandom.current();
        Location center = world.getWorldBorder().getCenter();
        double borderHalf = (world.getWorldBorder().getSize() / 2.0) - 100.0;
        int borderMax = (int) Math.max(100.0, borderHalf);
        int effectiveMax = Math.min(MAX_RADIUS, borderMax);
        int effectiveMin = Math.min(MIN_RADIUS, Math.max(50, effectiveMax / 4));

        int[] fallback = null;
        int tries = preferGenerated ? 5 : 1;
        for (int i = 0; i < tries; i++) {
            int distX = rand.nextInt(effectiveMin, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);
            int distZ = rand.nextInt(0, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);
            if (rand.nextBoolean()) {
                int tmp = distX;
                distX = distZ;
                distZ = tmp;
            }
            int rawX = center.getBlockX() + distX;
            int rawZ = center.getBlockZ() + distZ;

            // Snap to chunk-interior local coordinates (4..11) so ±3 hazard & /rtpq offset checks NEVER touch another chunk!
            int chunkX = rawX >> 4;
            int chunkZ = rawZ >> 4;
            int safeX = (chunkX << 4) + rand.nextInt(4, 12);
            int safeZ = (chunkZ << 4) + rand.nextInt(4, 12);

            int[] candidate = new int[]{safeX, safeZ};
            if (fallback == null) fallback = candidate;
            if (!preferGenerated || world.isChunkGenerated(chunkX, chunkZ)) {
                return candidate;
            }
        }
        return fallback;
    }

    private Location checkChunkSafety(World world, Chunk chunk, int x, int z) {
        if (chunk == null) return null;
        int chunkBaseX = chunk.getX() << 4;
        int chunkBaseZ = chunk.getZ() << 4;
        int baseLx = x - chunkBaseX;
        int baseLz = z - chunkBaseZ;

        // Try the chosen interior point plus 4 other interior points inside this SAME loaded chunk
        for (int[] off : INTERIOR_OFFSETS) {
            int lx = Math.max(4, Math.min(11, baseLx + off[0]));
            int lz = Math.max(4, Math.min(11, baseLz + off[1]));
            Location loc = checkColumnSafety(world, chunkBaseX + lx, chunkBaseZ + lz);
            if (loc != null) return loc;
        }
        return null;
    }

    private Location checkColumnSafety(World world, int x, int z) {
        World.Environment env = world.getEnvironment();

        // 1. NETHER: strictly scan y = 32 to 120 for whitelisted Nether ground + 2 full air blocks
        if (env == World.Environment.NETHER) {
            for (int y = 120; y >= 32; y--) {
                Block ground = world.getBlockAt(x, y, z);
                if (!isWhitelistedGround(env, ground.getType())) continue;

                Block feet = world.getBlockAt(x, y + 1, z);
                Block head = world.getBlockAt(x, y + 2, z);
                if (!isSafeStandSpace(feet, head)) continue;
                if (!hasNoAdjacentHazards(world, x, y + 1, z)) continue;

                Location loc = new Location(world, x + 0.5, y + 1.0, z + 0.5);
                if (world.getWorldBorder().isInside(loc)) return loc;
            }
            return null;
        }

        // 2. OVERWORLD & THE END: scan from surface down to find whitelisted solid terrain
        int highestY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        int minSafeY = (env == World.Environment.THE_END) ? 45 : (world.getMinHeight() + 5);
        if (highestY < minSafeY || highestY >= world.getMaxHeight() - 3) {
            return null;
        }

        int groundY = highestY;
        while (groundY >= minSafeY) {
            Material mat = world.getBlockAt(x, groundY, z).getType();
            if (isWhitelistedGround(env, mat)) {
                break;
            }
            // Stop immediately if we hit water, lava, or a non-whitelisted solid roof/structure
            if (mat == Material.WATER || mat == Material.LAVA) {
                return null;
            }
            groundY--;
        }
        if (groundY < minSafeY) {
            return null;
        }

        Block ground = world.getBlockAt(x, groundY, z);
        if (!isWhitelistedGround(env, ground.getType())) return null;

        Block feet = world.getBlockAt(x, groundY + 1, z);
        Block head = world.getBlockAt(x, groundY + 2, z);
        if (!isSafeStandSpace(feet, head)) return null;
        if (!hasNoAdjacentHazards(world, x, groundY + 1, z)) return null;

        // Extra End void protection: must have solid ground below AND at least 5 solid neighbors around the landing block
        if (env == World.Environment.THE_END) {
            if (!world.getBlockAt(x, groundY - 1, z).getType().isSolid()) {
                return null;
            }
            int solidNeighbors = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    if (world.getBlockAt(x + dx, groundY, z + dz).getType().isSolid()
                            || world.getBlockAt(x + dx, groundY - 1, z + dz).getType().isSolid()) {
                        solidNeighbors++;
                    }
                }
            }
            if (solidNeighbors < 5) {
                return null;
            }
        }

        Location loc = new Location(world, x + 0.5, groundY + 1.0, z + 0.5);
        return world.getWorldBorder().isInside(loc) ? loc : null;
    }

    private boolean isWhitelistedGround(World.Environment env, Material mat) {
        return switch (env) {
            case NETHER -> NETHER_SAFE_GROUND.contains(mat);
            case THE_END -> END_SAFE_GROUND.contains(mat);
            default -> OVERWORLD_SAFE_GROUND.contains(mat);
        };
    }

    private boolean isSafeStandSpace(Block feet, Block head) {
        return isAirOrSafePassable(feet) && head.getType().isAir();
    }

    private boolean hasNoAdjacentHazards(World world, int x, int feetY, int z) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Material feetMat = world.getBlockAt(x + dx, feetY, z + dz).getType();
                Material groundMat = world.getBlockAt(x + dx, feetY - 1, z + dz).getType();
                if (isHazardous(feetMat) || isHazardous(groundMat)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isAirOrSafePassable(Block block) {
        Material type = block.getType();
        return type.isAir() || (block.isPassable() && !block.isLiquid() && !isHazardous(type));
    }

    private boolean isHazardous(Material type) {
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
