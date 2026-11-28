package com.strudsen.rtp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

public class StrudsRTP extends JavaPlugin implements CommandExecutor, Listener {

    // Super far away from spawn (0, 0): 15,000 to 100,000 blocks out
    private static final int MIN_RADIUS = 15_000;
    private static final int MAX_RADIUS = 100_000;
    private static final int MAX_ATTEMPTS = 15;

    private final Queue<UUID> rtpQueue = new LinkedList<>();
    private final Set<UUID> teleporting = new HashSet<>();

    @Override
    public void onEnable() {
        if (getCommand("rtp") != null) {
            getCommand("rtp").setExecutor(this);
        }
        if (getCommand("rtpqueue") != null) {
            getCommand("rtpqueue").setExecutor(this);
        }
        getServer().getPluginManager().registerEvents(this, this);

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

        getLogger().info("StrudsRTP enabled!");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("Only players can use RTP commands.", NamedTextColor.RED));
            return true;
        }

        String cmd = command.getName().toLowerCase();

        if (cmd.equals("rtp")) {
            handleSoloRtp(player);
            return true;
        }

        if (cmd.equals("rtpqueue")) {
            handleQueueRtp(player);
            return true;
        }

        return true;
    }

    private void handleSoloRtp(Player player) {
        if (teleporting.contains(player.getUniqueId())) {
            player.sendMessage(Component.text("Already finding a safe location for you...", NamedTextColor.YELLOW));
            return;
        }

        // Remove from queue if they decide to solo RTP
        rtpQueue.remove(player.getUniqueId());
        teleporting.add(player.getUniqueId());

        player.sendMessage(Component.text("Searching for a safe location far from spawn...", NamedTextColor.AQUA));
        World world = getTargetWorld(player);

        findSafeLocationAsync(world, 0).thenAccept(loc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(player.getUniqueId());
                if (!player.isOnline()) return;

                if (loc == null) {
                    player.sendMessage(Component.text("Could not find a safe spot after " + MAX_ATTEMPTS + " tries. Run /rtp again!", NamedTextColor.RED));
                    return;
                }

                player.teleportAsync(loc).thenAccept(success -> {
                    if (success) {
                        player.playSound(loc, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                        player.sendMessage(Component.text("Randomly teleported to ", NamedTextColor.GREEN)
                                .append(Component.text(String.format("X: %d, Y: %d, Z: %d", loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()), NamedTextColor.GOLD))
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

        // Toggle off if already in queue
        if (rtpQueue.remove(uuid)) {
            player.sendMessage(Component.text("You left the RTP Queue.", NamedTextColor.RED));
            player.sendActionBar(Component.empty());
            return;
        }

        // Clean any offline players from front of queue
        while (!rtpQueue.isEmpty() && Bukkit.getPlayer(rtpQueue.peek()) == null) {
            rtpQueue.poll();
        }

        // Check if someone is already waiting
        if (!rtpQueue.isEmpty()) {
            UUID partnerId = rtpQueue.poll();
            Player partner = Bukkit.getPlayer(partnerId);

            if (partner != null && partner.isOnline() && !partner.equals(player)) {
                startPairTeleport(partner, player);
                return;
            }
        }

        // Otherwise add player to queue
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

        World world = getTargetWorld(p1);

        findSafeLocationAsync(world, 0).thenAccept(baseLoc -> {
            Bukkit.getScheduler().runTask(this, () -> {
                teleporting.remove(p1.getUniqueId());
                teleporting.remove(p2.getUniqueId());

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

                // Place players 4 blocks apart facing each other at the exact same spot
                Location loc1 = baseLoc.clone().add(-2.0, 0, 0);
                loc1.setYaw(-90f); // Facing East (+X)

                Location loc2 = baseLoc.clone().add(2.0, 0, 0);
                loc2.setYaw(90f);  // Facing West (-X)

                // Ensure feet blocks at offsets are safe/clear
                loc1.setY(world.getHighestBlockYAt(loc1) + 1.0);
                loc2.setY(world.getHighestBlockYAt(loc2) + 1.0);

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

                String coords = String.format("X: %d, Y: %d, Z: %d", baseLoc.getBlockX(), baseLoc.getBlockY(), baseLoc.getBlockZ());
                p1.sendMessage(Component.text("Teleported together to " + coords + "!", NamedTextColor.GREEN));
                p2.sendMessage(Component.text("Teleported together to " + coords + "!", NamedTextColor.GREEN));
            });
        });
    }

    private World getTargetWorld(Player player) {
        // Always RTP in the main overworld if player is in Nether/End, otherwise their current overworld
        if (player.getWorld().getEnvironment() == World.Environment.NORMAL) {
            return player.getWorld();
        }
        return Bukkit.getWorlds().get(0);
    }

    private CompletableFuture<Location> findSafeLocationAsync(World world, int attempt) {
        if (attempt >= MAX_ATTEMPTS) {
            return CompletableFuture.completedFuture(null);
        }

        ThreadLocalRandom rand = ThreadLocalRandom.current();
        double borderLimit = (world.getWorldBorder().getSize() / 2.0) - 64.0;
        int effectiveMax = (int) Math.min(MAX_RADIUS, Math.max(MIN_RADIUS + 1000, borderLimit));

        int distX = rand.nextInt(MIN_RADIUS, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);
        int distZ = rand.nextInt(MIN_RADIUS, effectiveMax + 1) * (rand.nextBoolean() ? 1 : -1);

        int chunkX = distX >> 4;
        int chunkZ = distZ >> 4;

        return world.getChunkAtAsync(chunkX, chunkZ, true).thenCompose(chunk -> {
            Location candidate = checkChunkSafety(world, chunk, distX, distZ);
            if (candidate != null) {
                return CompletableFuture.completedFuture(candidate);
            }
            return findSafeLocationAsync(world, attempt + 1);
        });
    }

    private Location checkChunkSafety(World world, Chunk chunk, int x, int z) {
        int highestY = world.getHighestBlockYAt(x, z);
        if (highestY <= world.getMinHeight() + 1 || highestY >= world.getMaxHeight() - 3) {
            return null;
        }

        Block ground = world.getBlockAt(x, highestY, z);
        Block feet = world.getBlockAt(x, highestY + 1, z);
        Block head = world.getBlockAt(x, highestY + 2, z);

        if (!ground.getType().isSolid()) return null;
        if (isUnsafeBlock(ground.getType())) return null;
        if (!feet.isPassable() || feet.isLiquid()) return null;
        if (!head.isPassable() || head.isLiquid()) return null;

        return new Location(world, x + 0.5, highestY + 1.0, z + 0.5);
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
