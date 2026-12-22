package me.SuperRonanCraft.BetterRTP.references.rtpinfo;

import java.util.ArrayList;
import java.util.HashMap;
import me.SuperRonanCraft.BetterRTP.references.database.CooldownStore;
import me.SuperRonanCraft.BetterRTP.references.database.CooldownStore.Change;
import java.util.List;
import java.util.Map;
import java.sql.SQLException;
import java.util.UUID;

import javax.annotation.Nullable;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import lombok.Getter;
import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.database.DatabaseCooldowns;
import me.SuperRonanCraft.BetterRTP.references.database.DatabaseHandler;
import me.SuperRonanCraft.BetterRTP.references.file.FileOther;
import me.SuperRonanCraft.BetterRTP.references.player.HelperPlayer;
import me.SuperRonanCraft.BetterRTP.references.player.playerdata.PlayerData;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.worlds.WorldPlayer;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;

public class CooldownHandler {

    @Getter volatile boolean enabled, loaded, cooldownByWorld;
    @Getter private int defaultCooldownTime; //Global Cooldown timer
    private int lockedAfter; //Rtp's before being locked
    private volatile int generation;
    private static final int MAX_RETRIES = 5;
    private long nextWarning;
    private int suppressed;
    private final CooldownStore store = new CooldownStore();
    private final Map<UUID, List<Overlay>> loading = new HashMap<>();

    // A login can read the SQLite file before an older session has finished committing.
    private static final class Overlay {
        final Map<String, Change> worlds = new HashMap<>();
        Change latest;
        void include(Change change) {
            latest = change;
            if (change.world() != null) worlds.put(change.world(), change);
        }
    }

    public boolean openStorage() {
        BetterRTP plugin = BetterRTP.getInstance();
        return store.open(plugin.getDataFolder().toPath().resolve("data"), DatabaseHandler.getCooldowns(), plugin.getLogger());
    }

    public boolean isSaveIdle() {
        return store.idle();
    }

    public void close() {
        generation++;
        loaded = false;
        store.close();
    }

    public void load() {
        //configfile = new File(BetterRTP.getInstance().getDataFolder(), "data/cooldowns.yml");
        FileOther.FILETYPE config = FileOther.FILETYPE.CONFIG;
        enabled = config.getBoolean("Settings.Cooldown.Enabled");
        loaded = false;
        if (enabled) {
            defaultCooldownTime = config.getInt("Settings.Cooldown.Time");
            BetterRTP.debug("Cooldown = " + defaultCooldownTime);
            lockedAfter = config.getInt("Settings.Cooldown.LockAfter");
            cooldownByWorld = config.getBoolean("Settings.Cooldown.PerWorld");
        }
        queueDownload(++generation);
    }

    private void queueDownload(int epoch) {
        AsyncHandler.asyncLater(() -> {
            if (epoch != generation) return;
            if (!storageReady()) {
                queueDownload(epoch);
                return;
            }
            loaded = true;
            if (enabled) for (Player p : Bukkit.getOnlinePlayers()) {
                if (epoch != generation) return;
                begin(p, null, false);
            }
        }, 10L);
    }

    private boolean storageReady() {
        return store.ready() && DatabaseHandler.getPlayers().isLoaded()
                && (!cooldownByWorld || DatabaseHandler.getCooldowns().isLoaded());
    }

    public void add(Player player, World world) {
        prepareAdd(player, world).run();
    }

    // Capture the session before dispatch; quit may remove it before completion.
    public Runnable prepareAdd(Player player, World world) {
        if (!enabled) return () -> {};
        PlayerData playerData = getData(player);
        UUID id = player.getUniqueId();
        boolean perWorld = cooldownByWorld;
        String name = perWorld && DatabaseCooldowns.allowsWorld(world.getName()) ? world.getName() : null;
        return () -> {
            boolean schedule;
            synchronized (this) {
                long time = System.currentTimeMillis();
                PlayerData current = BetterRTP.getInstance().getPlayerDataManager().getData(id);
                PlayerData base = current != null && current.cooldownReady ? current : playerData;
                Change trip = new Change(UUID.randomUUID(), id, base.getRtpCount() + 1, time,
                        name, name == null ? null : time);
                schedule = accept(trip);
                apply(trip, playerData, perWorld ? world : null);
                if (current != null && current != playerData) apply(trip, current, perWorld ? world : null);
            }
            if (schedule) dispatch();
        };
    }

    private static void apply(Change trip, PlayerData data, World world) {
        data.setRtpCount(trip.count());
        data.setGlobalCooldown(trip.time());
        if (world != null) data.getCooldowns().put(world, new CooldownData(trip.id(), trip.time()));
    }

    private boolean accept(Change change) {
        boolean schedule = store.enqueue(change);
        var reads = loading.get(change.id());
        if (reads != null) for (Overlay read : reads) read.include(change);
        return schedule;
    }

    private void dispatch() {
        AsyncHandler.async(store::drain);
    }

    @Nullable
    public CooldownData get(Player p, World world) {
        PlayerData data = getData(p);
        if (cooldownByWorld) {
            Map<World, CooldownData> cooldownData = getData(p).getCooldowns();
            if (data != null)
                return cooldownData.getOrDefault(world, null);
        } else if (data.getGlobalCooldown() > 0) {
            return new CooldownData(p.getUniqueId(), data.getGlobalCooldown());
        }
        return null;
    }

    public long timeLeft(CommandSender sendi, CooldownData data, WorldPlayer pWorld) {
        long cooldown = data.getTime();
        long timeLeft = ((cooldown / 1000) + pWorld.getCooldown()) - (System.currentTimeMillis() / 1000);
        //if (BetterRTP.getInstance().getSettings().isDelayEnabled() && !PermissionNode.BYPASS_DELAY.check(sendi))
        //    timeLeft = timeLeft + BetterRTP.getInstance().getSettings().getDelayTime();
        return timeLeft * 1000L;
    }

    public boolean locked(Player player) {
        return lockedAfter > 0 && getData(player).getRtpCount() >= lockedAfter;
    }

    public void removeCooldown(Player player, World world) {
        if (!enabled) return;
        boolean schedule;
        synchronized (this) {
            PlayerData data = getData(player);
            CooldownData old = data.getCooldowns().get(world);
            if (old == null && cooldownByWorld) return;
            boolean remove = lockedAfter <= 0 || data.getRtpCount() <= 0;
            if (old == null) data.setGlobalCooldown(0);
            else if (remove) data.getCooldowns().remove(world);
            String name = old != null && DatabaseCooldowns.allowsWorld(world.getName()) ? world.getName() : null;
            schedule = accept(new Change(UUID.randomUUID(), player.getUniqueId(), data.getRtpCount(),
                    data.getGlobalCooldown(), name, name != null && !remove ? old.getTime() : null));
        }
        if (schedule) dispatch();
    }

    public void savePlayer(PlayerData data) {
        boolean schedule;
        synchronized (this) {
            schedule = accept(new Change(UUID.randomUUID(), data.player.getUniqueId(), data.getRtpCount(),
                    data.getGlobalCooldown(), null, null));
        }
        if (schedule) dispatch();
    }

    public void requestLoad(Player player, @Nullable Runnable onReady) {
        begin(player, onReady, true);
    }

    // Compatibility entry for existing asynchronous callers.
    public void loadPlayer(Player player) {
        begin(player, null, false);
    }

    private void begin(Player player, Runnable onReady, boolean schedule) {
        PlayerData target = null;
        synchronized (this) {
            if (enabled) {
                PlayerData data = BetterRTP.getInstance().getPlayerDataManager().session(player);
                if (data == null || data.player != player || !player.isOnline()) return;
                if (!data.cooldownReady) {
                    if (onReady != null) data.afterCooldownLoad = onReady;
                    // The startup sweep picks up joins before database initialization.
                    if (data.loading || !storageReady()) return;
                    data.loading = true;
                    target = data;
                }
            }
        }
        if (target == null) {
            if (onReady != null) onReady.run();
            return;
        }
        PlayerData session = target;
        if (schedule) AsyncHandler.async(() -> readPlayer(session, 0));
        else readPlayer(session, 0);
    }

    private boolean current(PlayerData data) {
        return enabled && store.ready() && data.player.isOnline()
                && BetterRTP.getInstance().getPlayerDataManager().getData(data.player.getUniqueId()) == data;
    }

    private void readPlayer(PlayerData target, int attempt) {
        UUID id = target.player.getUniqueId();
        Overlay read = new Overlay();
        synchronized (this) {
            if (!current(target)) return;
            store.snapshot(id).forEach(read::include);
            loading.computeIfAbsent(id, ignored -> new ArrayList<>()).add(read);
        }
        Runnable onReady;
        try {
            PlayerData disk = new PlayerData(target.player);
            List<World> worlds = cooldownByWorld ? Bukkit.getWorlds() : List.of();
            for (World world : worlds) {
                CooldownData cooldown = DatabaseHandler.getCooldowns().readCooldown(id, world);
                if (cooldown != null) disk.getCooldowns().put(world, cooldown);
            }
            DatabaseHandler.getPlayers().readData(disk);
            synchronized (this) {
                if (!current(target)) return;
                target.setRtpCount(read.latest == null ? disk.getRtpCount() : read.latest.count());
                target.setGlobalCooldown(read.latest == null ? disk.getGlobalCooldown() : read.latest.time());
                target.getCooldowns().putAll(disk.getCooldowns());
                for (World world : worlds) {
                    Change override = read.worlds.get(world.getName());
                    if (override == null) continue;
                    if (override.date() == null) target.getCooldowns().remove(world);
                    else target.getCooldowns().put(world, new CooldownData(id, override.date()));
                }
                onReady = target.afterCooldownLoad;
                target.afterCooldownLoad = null;
                target.loading = false;
                target.cooldownReady = true;
            }
        } catch (SQLException | RuntimeException failure) {
            if (current(target)) retry(target, attempt, failure);
            return;
        } finally {
            synchronized (this) {
                List<Overlay> active = loading.get(id);
                active.remove(read);
                if (active.isEmpty()) loading.remove(id);
            }
        }
        if (onReady != null && current(target)) onReady.run();
    }

    private void retry(PlayerData target, int attempt, Exception failure) {
        boolean exhausted = attempt >= MAX_RETRIES;
        String message = null;
        synchronized (this) {
            if (exhausted) {
                target.loading = false;
                target.afterCooldownLoad = null;
            }
            long now = System.currentTimeMillis();
            if (now >= nextWarning) {
                nextWarning = now + 10000;
                message = "Cooldown login read failed for " + target.player.getUniqueId()
                        + (exhausted ? "; retries exhausted, rejoin after recovery" : "; retrying asynchronously")
                        + "; suppressed=" + suppressed + "; " + failure;
                suppressed = 0;
            } else suppressed++;
        }
        if (message != null) BetterRTP.getInstance().getLogger().warning(message);
        if (!exhausted) AsyncHandler.asyncLater(() -> readPlayer(target, attempt + 1), 20L << attempt);
    }

    public boolean loadedPlayer(Player player) {
        PlayerData data = BetterRTP.getInstance().getPlayerDataManager().getData(player.getUniqueId());
        return store.ready() && data != null && data.player == player && data.cooldownReady;
    }

    @Nullable
    private DatabaseCooldowns getDatabaseWorlds() {
        if (cooldownByWorld)
            return DatabaseHandler.getCooldowns();
        return null;
    }

    private PlayerData getData(Player p) {
        return HelperPlayer.getData(p);
    }
}

//Old yaml file based system, no longer useful as of 3.3.1
/*@Deprecated
    static class OldCooldownConverter {

        static void loadOldCooldowns() {
            File file = new File(BetterRTP.getInstance().getDataFolder(), "data/cooldowns.yml");
            YamlConfiguration config = getFile(file);
            if (config == null) return;
            if (config.getBoolean("Converted")) return;
            List<CooldownData> cooldownData = new ArrayList<>();
            for (String id : config.getConfigurationSection("").getKeys(false)) {
                try {
                    Long time = config.getLong(id + ".Time");
                    UUID uuid = UUID.fromString(id);
                    int uses = config.getInt(id + ".Attempts");
                    cooldownData.add(new CooldownData(uuid, time, uses));
                } catch (IllegalArgumentException e) {
                    //Invalid UUID
                }
            }
            config.set("Converted", true);
            try {
                config.save(file);
            } catch (IOException e) {
                e.printStackTrace();
            }
            BetterRTP.getInstance().getLogger().info("Cooldowns converting to new database...");
            AsyncHandler.async(() -> {
                BetterRTP.getInstance().getDatabaseCooldowns().setCooldown(cooldownData);
                BetterRTP.getInstance().getLogger().info("Cooldowns have been converted to the new database!");
            });
        }

        private static YamlConfiguration getFile(File configfile) {
            if (!configfile.exists()) {
                return null;
            }
            try {
                YamlConfiguration config = new YamlConfiguration();
                config.load(configfile);
                return config;
            } catch (IOException | InvalidConfigurationException e) {
                e.printStackTrace();
            }
            return null;
        }
    }*/
