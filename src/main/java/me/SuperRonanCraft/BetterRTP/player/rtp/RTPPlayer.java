package me.SuperRonanCraft.BetterRTP.player.rtp;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.player.commands.RTP_SETUP_TYPE;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_FailedEvent;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_FindLocationEvent;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.QueueData;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.NewcomerLanding;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.LandingTerrain;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.QueueHandler;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.RandomLocation;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.worlds.WORLD_TYPE;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.worlds.WorldPlayer;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import lombok.Getter;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.OwnerTime;
import me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins.RTP_Lands;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_TeleportEvent;

public class RTPPlayer {

    @Getter private final Player player;
    private final RTP settings;
    @Getter WorldPlayer worldPlayer;
    @Getter RTP_TYPE type;
    private final World targetWorld;
    private final WORLD_TYPE worldType;
    private final int minY;
    private final int maxY;
    private final List<String> biomes;
    private NewcomerLanding landing;
    private NewcomerLanding.Tier tier;
    private int bottom, top;
    private boolean scoped;
    private OwnerTime.Budget owners;
    private LandingGroups.Search group;
    private boolean preferDistant;
    private int indexWaits;
    private final AtomicInteger attempts = new AtomicInteger();
    private final Set<Long> attemptedChunks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final Map<String, AtomicInteger> failureReasons = new ConcurrentHashMap<>();
    private final AtomicReference<String> lastFailure = new AtomicReference<>("none");

    RTPPlayer(Player player, RTP settings, WorldPlayer worldPlayer, RTP_TYPE type) {
        this.player = player;
        this.settings = settings;
        this.worldPlayer = worldPlayer;
        this.type = type;
        this.targetWorld = worldPlayer.getWorld();
        this.worldType = worldPlayer.getWorldtype() == null ? WORLD_TYPE.NORMAL : worldPlayer.getWorldtype();
        this.minY = worldPlayer.getMinY();
        this.maxY = worldPlayer.getMaxY();
        this.biomes = worldPlayer.getBiomes() == null ? List.of() : List.copyOf(worldPlayer.getBiomes());
    }

    public int getAttempts() {
        return attempts.get();
    }

    void randomlyTeleport(CommandSender sendi) {
        if (finished.get())
            return;
        AsyncHandler.syncAtEntity(player, () -> randomlyTeleportOwned(sendi));
    }

    private void randomlyTeleportOwned(CommandSender sendi) {
        int previousAttempts = attempts.get();
        try {
            if (finished.get())
                return;
            if (!player.isOnline()) {
                finish();
                return;
            }
            if (worldPlayer.getPlayerInfo() instanceof SurvivalEntry.EntryRequest entry && !entry.ready(player, targetWorld)) {
                finish();
                player.sendMessage("主城入口或当前位置已改变，传送已取消。");
                return;
            }
            if (attempts.get() >= settings.maxAttempts) {
                metMax(sendi);
                return;
            }

            if (tier == null) {
                landing = settings.newcomerLanding;
                try {
                    tier = landing.select(player, targetWorld.getName());
                } catch (RuntimeException error) {
                    finish();
                    NewcomerLanding.warn(getPl().getLogger(), error);
                    player.sendMessage(Component.text("暂时无法读取游戏时长，请稍后重试。",
                            NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false));
                    return;
                }
                scoped = landing.worlds().contains(targetWorld.getName());
                if (tier == NewcomerLanding.Tier.NEW) {
                    owners = new OwnerTime.Budget();
                    preferDistant = landing.preferDistant() && "world".equals(targetWorld.getName())
                            && worldPlayer.setup_type == RTP_SETUP_TYPE.DEFAULT && worldType == WORLD_TYPE.NORMAL
                            && worldPlayer.getShape() == RTP_SHAPE.SQUARE && !worldPlayer.getUseWorldborder()
                            && worldPlayer.getMaxRadius() <= 30000
                            && (type == RTP_TYPE.COMMAND || type == RTP_TYPE.FORCED);
                    if (landing.parties() && (type == RTP_TYPE.COMMAND || type == RTP_TYPE.FORCED))
                        group = settings.getGroups().begin(player.getUniqueId(), targetWorld.getUID());
                }
                if (scoped) {
                    bottom = targetWorld.getMinHeight();
                    top = targetWorld.getMaxHeight();
                }
            }
            var buffer = getPl().getLandsBuffer();
            if (owners != null && landing.buffer() > 0 && buffer != null && !buffer.ready(targetWorld)) {
                awaitIndex(() -> randomlyTeleportOwned(sendi));
                return;
            }
            RTP_FindLocationEvent event = new RTP_FindLocationEvent(this);
            Bukkit.getPluginManager().callEvent(event);
            attempts.incrementAndGet();
            if (event.isCancelled()) {
                recordFailure("EVENT_CANCELLED", null);
                retry(sendi);
                return;
            }

            Location eventLocation = event.getLocation();
            if (eventLocation != null) {
                // External candidate selection takes precedence over temporary sites.
                if (group != null) group.release();
                group = null;
                eventLocation = eventLocation.clone();
            } else if (group != null) {
                eventLocation = group.next(targetWorld, attemptedChunks);
                if (eventLocation != null && !isWithinBounds(eventLocation)) {
                    rejectCandidate(sendi, null, "OUT_OF_RANGE", null);
                    return;
                }
            }
            final Location requestedLocation = eventLocation;
            AsyncHandler.async(() -> findCandidate(sendi, requestedLocation));
        } catch (Throwable error) {
            attempts.compareAndSet(previousAttempts, previousAttempts + 1);
            recordFailure("START_ERROR", error);
            retry(sendi);
        }
    }

    private void findCandidate(CommandSender sendi, Location requestedLocation) {
        if (finished.get())
            return;
        Location candidate = null;
        try {
            Location location = requestedLocation;
            if (location == null) {
                QueueData queueData = QueueHandler.getRandomAsync(worldPlayer);
                if (queueData != null) {
                    location = queueData.getLocation();
                } else if (preferDistant) {
                    preferDistant = false;
                    location = RandomLocation.generateDistantSquare(worldPlayer);
                } else {
                    location = RandomLocation.generateLocation(worldPlayer);
                }
            }
            if (location == null) {
                rejectCandidate(sendi, null, "NO_COORDINATE", null);
                return;
            }

            candidate = location.clone();
            if (candidate.getWorld() == null || !targetWorld.getUID().equals(candidate.getWorld().getUID())) {
                rejectCandidate(sendi, candidate, "WRONG_WORLD", null);
                return;
            }
            if (!attemptedChunks.add(chunkKey(candidate))) {
                rejectCandidate(sendi, candidate, "DUPLICATE_CHUNK", null);
                return;
            }

            final Location selected = candidate;
            AsyncHandler.loadChunk(selected).whenComplete((chunk, error) -> {
                if (finished.get() || !getPl().isEnabled())
                    return;
                if (error != null || chunk == null) {
                    rejectCandidate(sendi, selected, "LOAD_ERROR", error);
                    return;
                }

                try {
                    AsyncHandler.syncAtLocation(selected, () -> {
                        if (finished.get())
                            return;
                        try {
                            ChunkSnapshot snapshot = chunk.getChunkSnapshot(true, true, false);
                            AsyncHandler.async(() -> evaluateSnapshot(sendi, selected, snapshot));
                        } catch (Throwable snapshotError) {
                            rejectCandidate(sendi, selected, "SNAPSHOT_ERROR", snapshotError);
                        }
                    });
                } catch (Throwable scheduleError) {
                    rejectCandidate(sendi, selected, "REGION_SCHEDULE_ERROR", scheduleError);
                }
            });
        } catch (Throwable error) {
            rejectCandidate(sendi, candidate, "CANDIDATE_ERROR", error);
        }
    }

    private void evaluateSnapshot(CommandSender sendi, Location candidate, ChunkSnapshot snapshot) {
        if (finished.get())
            return;
        try {
            if (scoped && landing.mapArt() && NewcomerLanding.floatingArt(snapshot, bottom, top)) {
                rejectCandidate(sendi, candidate, "FLOATING_ART", null);
                return;
            }
            LandingTerrain terrain = tier == NewcomerLanding.Tier.NORMAL ? null
                    : new LandingTerrain(snapshot, bottom, top, landing.excluded());
            Location safe = RandomLocation.getSafeLocation(worldType, targetWorld, snapshot, candidate,
                    minY, maxY, biomes, terrain);
            if (safe == null && terrain != null && terrain.evaluated()) {
                rejectCandidate(sendi, candidate, terrain.reason(), null);
                return;
            }
            validate(sendi, candidate, safe, terrain);
        } catch (Throwable snapshotError) {
            rejectCandidate(sendi, candidate, "SNAPSHOT_SCAN_ERROR", snapshotError);
        }
    }

    private void validate(CommandSender sendi, Location candidate, Location safe, LandingTerrain terrain) {
        AsyncHandler.syncAtLocation(candidate, () -> {
            if (finished.get())
                return;
            try {
                Location resolved = safe;
                if (resolved == null) {
                    // Some generators have incomplete snapshot heightmaps. Only the region owns live blocks.
                    resolved = RandomLocation.getSafeLocation(worldType, targetWorld, candidate, minY, maxY,
                            terrain == null ? biomes : null);
                    if (resolved == null) {
                        rejectCandidate(sendi, candidate, "NO_SAFE_BLOCK", null);
                        return;
                    }
                    if (terrain != null) {
                        Location fallback = resolved;
                        AsyncHandler.async(() -> {
                            if (finished.get()) return;
                            try {
                                if (terrain.accept(fallback) || terrain.secondChoice() != null)
                                    validate(sendi, candidate, fallback, terrain);
                                else
                                    rejectCandidate(sendi, candidate, terrain.reason(), null);
                            } catch (Throwable error) {
                                rejectCandidate(sendi, candidate, "FALLBACK_SCAN_ERROR", error);
                            }
                        });
                        return;
                    }
                }
                if (terrain != null && (!terrain.stillSafe(resolved)
                        || RandomLocation.badBiome(resolved.getBlock().getBiome().getKey().toString(), biomes))) {
                    rejectCandidate(sendi, candidate, "LIVE_SURFACE", null);
                    return;
                }
                if (!isWithinBounds(resolved)) {
                    rejectCandidate(sendi, candidate, "OUT_OF_RANGE", null);
                    return;
                }
                if (scoped && landing.blocked(resolved)) {
                    rejectCandidate(sendi, candidate, "AVOID_AREA", null);
                    return;
                }
                if (group != null && !group.validate(resolved)) {
                    rejectCandidate(sendi, candidate, "GROUP_DISTANCE", null);
                    return;
                }
                if (!checkDepends(resolved)) {
                    rejectCandidate(sendi, candidate, "CLAIMED", null);
                    return;
                }
                var buffer = getPl().getLandsBuffer();
                if (owners != null && landing.buffer() > 0 && buffer != null) {
                    String reason = buffer.reject(resolved, landing.buffer(), landing.limit(), owners);
                    if ("LANDS_INDEX_PENDING".equals(reason)) {
                        Location point = resolved;
                        AsyncHandler.syncAtEntity(player, () -> awaitIndex(() -> validate(sendi, candidate, point, terrain)));
                        return;
                    }
                    if (reason != null) {
                        rejectCandidate(sendi, candidate, reason, null);
                        return;
                    }
                }
                Location finalSafe = resolved.add(0.5, 0, 0.5);
                AsyncHandler.syncAtEntity(player, () -> completeAttempt(sendi, finalSafe));
            } catch (RTP_Lands.Unavailable error) {
                rejectCandidate(sendi, candidate, "LANDS_ERROR", error);
            } catch (Throwable validationError) {
                rejectCandidate(sendi, candidate, "VALIDATION_ERROR", validationError);
            }
        });
    }

    // Entity thread. Do not discard a queue entry, charge or load another chunk
    // while a newly enabled index is warming up. One wait budget per request.
    private void awaitIndex(Runnable resume) {
        if (finished.get()) return;
        if (!player.isOnline()) {
            finish();
        } else if (indexWaits++ < 20) {
            AsyncHandler.syncAtEntityLater(player, resume, 2L);
        } else {
            finish();
            player.sendMessage(Component.text("领地数据暂不可用，请稍后重试。", NamedTextColor.GRAY));
            Bukkit.getPluginManager().callEvent(new RTP_FailedEvent(this));
            BetterRTP.debug("LANDS_INDEX_PENDING timeout for " + player.getName());
        }
    }

    private void rejectCandidate(CommandSender sendi, Location candidate, String reason, Throwable error) {
        if (finished.get())
            return;
        if (group != null) group.release();
        recordFailure(reason, error);
        if (candidate != null)
            QueueHandler.remove(candidate);
        if (error != null)
            getPl().getLogger().log(java.util.logging.Level.WARNING,
                    "RTP candidate failed for " + player.getName() + " at " + candidate
                            + " (attempt " + attempts.get() + ", reason=" + reason + ")", error);
        else
            BetterRTP.debug("RTP candidate rejected for " + player.getName() + " (attempt "
                    + attempts.get() + ", reason=" + reason + ")");
        returnToPlayer(sendi);
    }

    private void recordFailure(String reason, Throwable error) {
        failureReasons.computeIfAbsent(reason, ignored -> new AtomicInteger()).incrementAndGet();
        lastFailure.set(reason);
        if (error != null)
            BetterRTP.debug("RTP " + reason + ": " + error.getClass().getSimpleName() + ": " + error.getMessage());
    }

    private void returnToPlayer(CommandSender sendi) {
        if (finished.get())
            return;
        AsyncHandler.syncAtEntityLater(player, () -> randomlyTeleportOwned(sendi), 1L);
    }

    private void retry(CommandSender sendi) {
        if (attempts.get() >= settings.maxAttempts)
            metMax(sendi);
        else
            returnToPlayer(sendi);
    }

    private void completeAttempt(CommandSender sendi, Location tpLoc) {
        if (finished.get()) return;
        if (!player.isOnline()) {
            finish();
            return;
        }
        try {
            Location oldLocation = player.getLocation();
            tpLoc.setYaw(oldLocation.getYaw());
            tpLoc.setPitch(oldLocation.getPitch());
            RTP_TeleportEvent event = new RTP_TeleportEvent(player, tpLoc.clone(), worldPlayer.getWorldtype());
            Bukkit.getPluginManager().callEvent(event);
            Location changed = event.getLocation();
            if (changed == null || changed.getWorld() == null || ((scoped || landing.worlds().contains(changed.getWorld().getName()))
                    && (!targetWorld.equals(changed.getWorld()) || tpLoc.distanceSquared(changed) != 0))) {
                rejectCandidate(sendi, tpLoc, "DESTINATION_CHANGED", null);
                return;
            }
            if (group != null && !group.validate(changed)) {
                rejectCandidate(sendi, tpLoc, "GROUP_DEPARTED", null);
                return;
            }
            if (!finished.compareAndSet(false, true)) return;
            settings.teleport.sendPlayer(sendi, player, changed.clone(), worldPlayer, attempts.get(), type, group);
        } catch (Throwable error) {
            finish();
            getPl().getLogger().log(java.util.logging.Level.SEVERE,
                    "RTP completion failed for " + player.getName(), error);
            getPl().getPInfo().getRtping().remove(player);
        }
    }

    private void metMax(CommandSender sendi) {
        if (!finished.compareAndSet(false, true))
            return;
        getPl().getPInfo().getRtping().remove(player);
        if (group != null) group.release();
        settings.teleport.failedTeleport(player, sendi);
        if (worldPlayer.getPlayerInfo() instanceof SurvivalEntry.EntryRequest)
            player.sendMessage("未找到安全的随机落点，请稍后重新点击生存入口。");
        if (failureReasons.containsKey("LANDS_INDEX_PENDING") || failureReasons.containsKey("LANDS_ERROR"))
            player.sendMessage(Component.text("领地数据暂不可用，请稍后重试。", NamedTextColor.GRAY));
        Bukkit.getPluginManager().callEvent(new RTP_FailedEvent(this));
        getPl().getLogger().warning("RTP failed for " + player.getName() + " after " + attempts.get()
                + " attempts; last reason=" + lastFailure.get() + ", reasons=" + failureReasons);
    }

    private void finish() {
        if (group != null) group.release();
        finished.set(true);
        getPl().getPInfo().getRtping().remove(player);
    }

    private static long chunkKey(Location location) {
        long x = location.getBlockX() >> 4;
        long z = location.getBlockZ() >> 4;
        return (x << 32) ^ (z & 0xffffffffL);
    }

    public static boolean checkDepends(Location loc) {
        return RTPPluginValidation.checkLocation(loc);
    }

    private boolean isWithinBounds(Location location) {
        if (worldPlayer.getShape() == RTP_SHAPE.CIRCLE)
            return QueueHandler.isInCircle(location, worldPlayer);
        return QueueHandler.isInSquare(location, worldPlayer);
    }

    private BetterRTP getPl() {
        return BetterRTP.getInstance();
    }
}
