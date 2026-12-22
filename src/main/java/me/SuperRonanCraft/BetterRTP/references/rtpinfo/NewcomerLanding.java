package me.SuperRonanCraft.BetterRTP.references.rtpinfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/** Immutable settings for a single search. */
public record NewcomerLanding(Set<String> worlds, long limit, Set<String> excluded,
                              int buffer, boolean parties, boolean mapArt, List<Rectangle> zones, boolean preferDistant) {
    public NewcomerLanding(Set<String> worlds, long limit, Set<String> excluded,
                           int buffer, boolean parties, boolean mapArt, List<Rectangle> zones) {
        this(worlds, limit, excluded, buffer, parties, mapArt, zones, false);
    }
    public enum Tier { NEW, NORMAL }
    public record Rectangle(String world, int x1, int z1, int x2, int z2) {
        boolean contains(Location point) {
            return world.equals(point.getWorld().getName()) && point.getBlockX() >= x1
                    && point.getBlockX() <= x2 && point.getBlockZ() >= z1 && point.getBlockZ() <= z2;
        }
    }

    private static final AtomicLong nextWarning = new AtomicLong();

    public static NewcomerLanding load(ConfigurationSection config, Logger log) {
        ConfigurationSection section = config.getConfigurationSection("NewcomerLanding");
        if (section == null || !section.getBoolean("Enabled"))
            return new NewcomerLanding(Set.of(), 0, Set.of(), 0, false, false, List.of());
        long limit = 1440000;
        try {
            if ((!section.isInt("LimitSeconds") && !section.isLong("LimitSeconds")) || section.getLong("LimitSeconds") < 0)
                throw new IllegalArgumentException();
            limit = Math.multiplyExact(section.getLong("LimitSeconds"), 20L);
        } catch (IllegalArgumentException | ArithmeticException ex) {
            log.warning("Invalid NewcomerLanding.LimitSeconds, using 72000 seconds");
        }
        int radius = section.getInt("OwnerBufferBlocks", 128);
        if (radius < 0 || radius > 512) {
            log.warning("OwnerBufferBlocks must be within 0..512, using 128");
            radius = 128;
        }
        List<Rectangle> zones = new ArrayList<>();
        for (Map<?, ?> row : section.getMapList("AvoidAreas")) {
            try {
                int x1 = Integer.parseInt(String.valueOf(row.get("minX")));
                int x2 = Integer.parseInt(String.valueOf(row.get("maxX")));
                int z1 = Integer.parseInt(String.valueOf(row.get("minZ")));
                int z2 = Integer.parseInt(String.valueOf(row.get("maxZ")));
                if (x1 > x2 || z1 > z2 || !(row.get("world") instanceof String name))
                    throw new IllegalArgumentException();
                zones.add(new Rectangle(name, x1, z1, x2, z2));
            } catch (IllegalArgumentException ex) {
                log.warning("Skipping invalid NewcomerLanding.AvoidAreas entry: " + row);
            }
        }
        return new NewcomerLanding(Set.copyOf(section.getStringList("Worlds")), limit,
                Set.copyOf(section.getStringList("ExcludedBiomes")), radius,
                section.getBoolean("GroupsEnabled", true), section.getBoolean("AvoidMapArt", true), List.copyOf(zones),
                section.getBoolean("PreferDistant", true));
    }

    public Tier select(Player player, String world) {
        if (!worlds.contains(world))
            return Tier.NORMAL;
        int ticks = player.getStatistic(Statistic.PLAY_ONE_MINUTE);
        if (ticks < 0)
            throw new IllegalStateException("Negative play time");
        return ticks < limit ? Tier.NEW : Tier.NORMAL;
    }

    public boolean blocked(Location point) {
        for (Rectangle zone : zones)
            if (zone.contains(point)) return true;
        return false;
    }

    // Sample once per chunk before the ordinary scan can descend below an elevated platform.
    public static boolean floatingArt(ChunkSnapshot chunk, int bottom, int top) {
        int[] xs = new int[25], zs = new int[25], ys = new int[25];
        int count = 0;
        for (int x = 1; x < 16; x += 3) {
            for (int z = 1; z < 16; z += 3) {
                int y = Math.min(top - 1, chunk.getHighestBlockYAt(x, z));
                if (y < bottom + 16) continue;
                if (chunk.getBlockType(x, y, z).isAir()) y--;
                if (y < bottom + 16) continue;
                Material m = chunk.getBlockType(x, y, z);
                if (!m.name().endsWith("_CONCRETE") && !m.name().endsWith("_WOOL")) continue;
                xs[count] = x;
                zs[count] = z;
                ys[count++] = y;
            }
        }
        if (count < 20) return false;
        int floating = 0;
        for (int i = 0; i < count; i++) {
            int x = xs[i], z = zs[i], y = ys[i];
            if (chunk.getBlockType(x, y - 4, z).isAir() && chunk.getBlockType(x, y - 8, z).isAir()
                    && chunk.getBlockType(x, y - 16, z).isAir())
                ys[floating++] = y;
        }
        if (floating < 20) return false;
        java.util.Arrays.sort(ys, 0, floating);
        for (int i = 19; i < floating; i++)
            if (ys[i] - ys[i - 19] <= 2) return true;
        return false;
    }

    public static void warn(Logger logger, RuntimeException error) {
        long now = System.currentTimeMillis();
        long next = nextWarning.get();
        if (now >= next && nextWarning.compareAndSet(next, now + 60000))
            logger.log(Level.WARNING, "Cannot read play time for RTP", error);
    }
}
