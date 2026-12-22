package me.SuperRonanCraft.BetterRTP.player.rtp;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.SuperRonanCraft.BetterRTP.references.depends.DepEconomy.Payment;
import me.SuperRonanCraft.BetterRTP.references.helpers.HelperRTP_Check;

import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.player.rtp.effects.RTPEffect_Titles;
import me.SuperRonanCraft.BetterRTP.player.rtp.effects.RTPEffects;
import me.SuperRonanCraft.BetterRTP.references.PermissionNode;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_TeleportPostEvent;
import me.SuperRonanCraft.BetterRTP.references.customEvents.RTP_TeleportPreEvent;
import me.SuperRonanCraft.BetterRTP.references.messages.MessagesCore;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.worlds.WorldPlayer;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;

public class RTPTeleport {

    private final RTPEffects effects = new RTPEffects();

    void load() {
        effects.load();
    }

    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> deferredFood = new ConcurrentHashMap<>();
    private volatile boolean closing;

    public boolean isPending(UUID id) {
        return pending.containsKey(id);
    }

    // Capture A on the destination region, but only settle after the same future succeeds.
    public void observeArrival(Player player) {
        Pending request = pending.get(player.getUniqueId());
        if (request != null && request.player == player && request.world.getPlayerInfo() instanceof SurvivalEntry.First
                && request.arrival == null && AsyncHandler.isOwnedByCurrentRegion(player))
            request.arrival = player.getLocation();
    }

    public void joined(Player player) {
        if (!player.isOnline()) return;
        Integer food = deferredFood.remove(player.getUniqueId());
        if (food != null) player.setFoodLevel(Math.max(0, player.getFoodLevel() - food));
    }

    public void close() {
        closing = true;
        pending.values().forEach(Pending::abort);
        deferredFood.forEach((id, food) -> getPl().getLogger().warning(
                "RTP success with offline food charge pending player=" + id + " food=" + food));
        deferredFood.clear();
    }

    void sendPlayer(CommandSender sendi, Player p, Location loc, WorldPlayer wPlayer,
                    int attempts, RTP_TYPE type, LandingGroups.Search group) {
        Location oldLoc = p.getLocation();
        loadingTeleport(p, sendi);
        Pending request = new Pending(p, wPlayer, group);
        if (pending.putIfAbsent(request.id, request) != null) {
            if (group != null) group.release();
            return;
        }
        try {
            SurvivalEntry.First first = wPlayer.getPlayerInfo() instanceof SurvivalEntry.First f ? f : null;
            AsyncHandler.teleportAsync(p, loc, () -> (!(wPlayer.getPlayerInfo() instanceof SurvivalEntry.EntryRequest entry)
                    || entry.ready(p, loc.getWorld())) && request.reserve()).whenComplete((success, error) -> {
                if (error != null || !Boolean.TRUE.equals(success)) {
                    request.failed(error);
                    return;
                }
                Runnable effectsAfterLanding = () -> {
                    if (group != null) {
                        Location actual = p.getLocation();
                        if (loc.getWorld().equals(actual.getWorld()) && loc.getBlockX() == actual.getBlockX()
                                && loc.getBlockZ() == actual.getBlockZ()) group.landed(actual);
                    }
                    afterTeleport(p, loc, wPlayer, attempts, oldLoc, type);
                    if (sendi != p)
                        sendSuccessMsg(sendi, p.getName(), loc, wPlayer, false, attempts);
                    if (type == RTP_TYPE.JOIN && getPl().getSettings().isRtpOnFirstJoin_SetAsRespawn())
                        p.setBedSpawnLocation(loc, true);
                };
                if (first == null) request.arrived(effectsAfterLanding);
                else request.confirmFirst(first, loc, effectsAfterLanding);
            });
        } catch (RuntimeException error) {
            request.failed(error);
        }
    }

    // One entry owns the reservation, debit and in-progress flag until it is settled.
    private final class Pending {
        final Player player;
        final WorldPlayer world;
        final LandingGroups.Search group;
        final UUID id, request = UUID.randomUUID();
        final Runnable cooldown;
        Payment payment;
        volatile Location arrival;
        boolean success, done;

        Pending(Player player, WorldPlayer world, LandingGroups.Search group) {
            this.player = player;
            this.world = world;
            this.group = group;
            id = player.getUniqueId();
            cooldown = world.getPlayerInfo().isApplyCooldown() && HelperRTP_Check.applyCooldown(player)
                    ? getPl().getCooldowns().prepareAdd(player, world.getWorld()) : null;
        }

        synchronized boolean reserve() {
            if (closing || done || !player.isOnline()) return false;
            // Reload can invalidate the session while the destination is being searched.
            if (cooldown != null && !HelperRTP_Check.cooldownReady(player)) return false;
            payment = getPl().getEco().reserve(player, world, request);
            return payment != null;
        }

        void failed(Throwable error) {
            synchronized (this) {
                if (done) return;
                if (error != null) log("teleport failed", error);
                if (payment == null || payment.refund() == null) {
                    abort();
                    return;
                }
            }
            try {
                if (AsyncHandler.isOwnedByCurrentRegion(player)) abort();
                else AsyncHandler.sync(this::abort);
            } catch (RuntimeException rejected) {
                if (!closing) log("refund scheduling failed", rejected);
                // onDisable drains pending requests on the global thread.
            }
        }

        synchronized void abort() {
            if (done) return;
            if (success) {
                retired();
                return;
            }
            done = true;
            try {
                if (payment != null && payment.refund() != null) payment.refund().run();
            } finally {
                release();
                if (!closing && world.getPlayerInfo() instanceof SurvivalEntry.EntryRequest entry)
                    AsyncHandler.syncAtEntity(player, () -> entry.failed(player));
            }
        }

        void confirmFirst(SurvivalEntry.First first, Location loc, Runnable effects) {
            Runnable confirm = () -> {
                try {
                    synchronized (this) {
                        if (done) return;
                    }
                    if (first.landed(player, loc, arrival)) arrived(effects);
                    else failed(null);
                } catch (RuntimeException error) {
                    failed(error);
                }
            };
            try {
                if (AsyncHandler.isOwnedByCurrentRegion(player)) confirm.run();
                else if (AsyncHandler.isFolia()) {
                    if (player.getScheduler().run(getPl(), task -> confirm.run(), () -> failed(null)) == null)
                        failed(null);
                } else AsyncHandler.sync(confirm);
            } catch (RuntimeException error) {
                failed(error);
            }
        }

        void arrived(Runnable effects) {
            synchronized (this) {
                if (done) {
                    log("late arrival after cancellation; check payment", null);
                    return;
                }
                success = true;
                // This must not depend on a later entity task surviving logout.
                try {
                    if (cooldown != null) cooldown.run();
                } catch (RuntimeException error) {
                    log("success cooldown save failed", error);
                }
            }
            try {
                if (AsyncHandler.isOwnedByCurrentRegion(player)) finish(effects);
                else if (AsyncHandler.isFolia()) {
                    if (player.getScheduler().run(getPl(), task -> finish(effects), this::retired) == null)
                        retired();
                } else AsyncHandler.sync(() -> finish(effects));
            } catch (RuntimeException error) {
                log("arrival callback failed", error);
                retired();
            }
        }

        synchronized void retired() {
            if (done) return;
            done = true;
            if (payment.food() > 0) {
                deferredFood.merge(id, payment.food(), Integer::sum);
            }
            release();
            if (payment.food() > 0 && !closing) {
                // The new session may already have joined before the old future completed.
                AsyncHandler.sync(() -> {
                    Player current = org.bukkit.Bukkit.getPlayer(id);
                    if (current != null)
                        AsyncHandler.syncAtEntity(current, () -> joined(current));
                });
            }
        }

        void finish(Runnable effects) {
            synchronized (this) {
                if (done) return;
                if (!player.isOnline()) {
                    retired();
                    return;
                }
                done = true;
            }
            try {
                payment.consumeFood(player);
                effects.run();
            } catch (RuntimeException error) {
                log("arrival effects failed", error);
            } finally {
                release();
            }
        }

        void release() {
            if (group != null) group.release();
            getPl().getPInfo().getRtping().remove(player);
            pending.remove(id, this);
        }

        void log(String message, Throwable error) {
            getPl().getLogger().log(java.util.logging.Level.WARNING,
                    "RTP " + message + " request=" + request + " player=" + id, error);
        }
    }

    //Effects

    public void afterTeleport(Player p, Location loc, WorldPlayer wPlayer, int attempts, Location oldLoc, RTP_TYPE type) {
        //Only a successful rtp should run this OR '/rtp test'
        effects.getSounds().playTeleport(p);
        effects.getParticles().display(p);
        effects.getPotions().giveEffects(p);
        effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.TELEPORT, p, loc, attempts, 0);
        if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.TELEPORT))
            sendSuccessMsg(p, p.getName(), loc, wPlayer, true, attempts);
        getPl().getServer().getPluginManager().callEvent(new RTP_TeleportPostEvent(p, loc, oldLoc, wPlayer, type));
    }

    public boolean beforeTeleportInstant(CommandSender sendi, Player p) {
        RTP_TeleportPreEvent event = new RTP_TeleportPreEvent(p);
        getPl().getServer().getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            effects.getSounds().playDelay(p);
            effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.NODELAY, p, p.getLocation(), 0, 0);
            if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.NODELAY))
                MessagesCore.SUCCESS_TELEPORT.send(sendi);
        }
        return event.isCancelled();
    }

    public boolean beforeTeleportDelay(Player p, int delay) { //Only Delays should call this
        RTP_TeleportPreEvent event = new RTP_TeleportPreEvent(p);
        getPl().getServer().getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            effects.getSounds().playDelay(p);
            effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.DELAY, p, p.getLocation(), 0, delay);
            if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.DELAY))
                MessagesCore.DELAY.send(p, delay);
        }
        return event.isCancelled();
    }

    public void cancelledTeleport(Player p) { //Only Delays should call this
        effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.CANCEL, p, p.getLocation(), 0, 0);
        if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.CANCEL))
            MessagesCore.MOVED.send(p);
    }

    private void loadingTeleport(Player p, CommandSender sendi) {
        effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.LOADING, p, p.getLocation(), 0, 0);
        if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.LOADING) && sendStatusMessage()) { //Show msg if enabled or if not same player
            if (p == sendi)
                MessagesCore.SUCCESS_LOADING.send(sendi);
            MessagesCore.SUCCESS_LOADING.send(p);
        }
    }

    public void failedTeleport(Player p, CommandSender sendi) {
        effects.getTitles().showTitle(RTPEffect_Titles.RTP_TITLE_TYPE.FAILED, p, p.getLocation(), 0, 0);
        if (effects.getTitles().sendMsg(RTPEffect_Titles.RTP_TITLE_TYPE.FAILED))
            if (p == sendi)
                MessagesCore.FAILED_NOTSAFE.send(p, BetterRTP.getInstance().getRTP().maxAttempts);
            else
                MessagesCore.OTHER_NOTSAFE.send(sendi, Arrays.asList(
                        BetterRTP.getInstance().getRTP().maxAttempts,
                        p.getName()));
    }

    //Processing

    private void sendSuccessMsg(CommandSender sendi, String player, Location loc, WorldPlayer wPlayer, boolean sameAsPlayer, int attempts) {
        if (sameAsPlayer) {
            if (wPlayer.getPrice() == 0 || PermissionNode.BYPASS_ECONOMY.check(sendi))
                MessagesCore.SUCCESS_BYPASS.send(sendi, Arrays.asList(loc, attempts));
            else
                MessagesCore.SUCCESS_PAID.send(sendi, Arrays.asList(loc, wPlayer, attempts));
        } else
            MessagesCore.OTHER_SUCCESS.send(sendi, Arrays.asList(loc, player, attempts));
    }

    private boolean sendStatusMessage() {
        return getPl().getSettings().isStatusMessages();
    }

    private BetterRTP getPl() {
        return BetterRTP.getInstance();
    }
}
