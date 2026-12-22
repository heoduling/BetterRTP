package me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins;

import org.bukkit.Location;
import org.bukkit.Bukkit;
import me.angeschossen.lands.api.LandsIntegration;

public class RTP_Lands implements RegionPluginCheck {

    public static final class Unavailable extends IllegalStateException {
        public Unavailable(Throwable cause) {
            super("Lands could not verify the destination", cause);
        }
    }

    // Lands 1.15 keeps every integration key for its entire lifetime. Reuse its own
    // public read-only queries without registering each hot-loaded BetterRTP instance.
    static LandsIntegration readApi() {
        var lands = Bukkit.getPluginManager().getPlugin("Lands");
        if (lands == null || !lands.isEnabled())
            throw new IllegalStateException("Lands is offline");
        return LandsIntegration.of(lands);
    }

    public static boolean canReturn(java.util.UUID id, Location loc) {
        if (Bukkit.getPluginManager().getPlugin("Lands") == null)
            return !REGIONPLUGINS.LANDS.isEnabled();
        LandsIntegration api = readApi();
        var area = api.getArea(loc);
        if (area == null)
            return api.getLandByChunk(loc.getWorld(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4) == null;
        var member = api.getLandPlayer(id);
        return member != null && area.canEnter(member, false);
    }

    public boolean check(Location loc) {
        boolean result = true;
        if (REGIONPLUGINS.LANDS.isEnabled())
            try {
                LandsIntegration api = readApi();
                result = api.getArea(loc) == null
                        && api.getLandByChunk(loc.getWorld(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4) == null;
            } catch (RuntimeException | LinkageError e) {
                throw new Unavailable(e);
            }
        return result;
    }
}
