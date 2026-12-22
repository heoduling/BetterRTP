package me.SuperRonanCraft.BetterRTP.player.rtp;

import java.util.*;
import java.util.concurrent.TimeUnit;
import org.bukkit.Location;
import org.bukkit.World;

/** Temporary launch sites. No player, world, or live position references. */
public final class LandingGroups {
    private record Point(int x, int z) {
        boolean near(Point other) {
            double distance = Math.hypot(x - other.x, z - other.z);
            return distance >= 48 && distance <= 96;
        }
    }
    private static final class Site {
        final UUID world;
        final long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(15);
        final Map<UUID, Point> members = new HashMap<>();
        final Map<UUID, Hold> pending = new HashMap<>();
        final Point anchor;
        int usedSlots = 1; // Slot zero is the successful first landing.
        Site(UUID world, UUID player, Point point) {
            this.world = world;
            anchor = point;
            members.put(player, point);
        }
    }
    private record Hold(int slot, Point point, long expires) {}
    private final List<Site> sites = new ArrayList<>();
    private long generation;

    public synchronized void clear() {
        sites.clear();
        generation++;
    }

    public synchronized void quit(UUID player) {
        for (Site site : sites) site.pending.remove(player);
        departed(player, null);
    }

    // Successful teleports/respawns can retire an existing membership. Never cancel
    // the incoming player's own pending teleport from PlayerTeleportEvent.
    public synchronized void departed(UUID player, Location to) {
        for (Iterator<Site> it = sites.iterator(); it.hasNext();) {
            Site site = it.next();
            Point point = site.members.get(player);
            if (point == null) continue;
            if (to != null && to.getWorld() != null && site.world.equals(to.getWorld().getUID())
                    && Math.hypot((double) to.getBlockX() - point.x, (double) to.getBlockZ() - point.z) <= 96)
                continue;
            site.members.remove(player);
            if (site.members.isEmpty()) {
                site.pending.clear();
                it.remove();
            }
        }
    }

    private void expire() {
        long now = System.nanoTime();
        sites.removeIf(site -> now >= site.end);
        for (Site site : sites) site.pending.values().removeIf(hold -> now >= hold.expires);
    }

    public synchronized Search begin(UUID player, UUID world) {
        expire();
        for (Site site : sites)
            if (site.world.equals(world) && (site.members.containsKey(player) || site.pending.containsKey(player)))
                return null;
        return new Search(player, world, generation);
    }

    public final class Search {
        private final UUID player, world;
        private final long epoch;
        private final Set<Long> tried = new HashSet<>(2);
        private Site site;
        private Hold reservation;

        private Search(UUID player, UUID world, long epoch) {
            this.player = player;
            this.world = world;
            this.epoch = epoch;
        }

        public Location next(World target) {
            return next(target, Collections.emptySet());
        }

        Location next(World target, Set<Long> attemptedChunks) {
            synchronized (LandingGroups.this) {
                release();
                if (generation != epoch || tried.size() >= 2) return null;
                expire();
                for (Site candidate : sites) {
                    if (!candidate.world.equals(world) || Integer.bitCount(candidate.usedSlots) + candidate.pending.size() >= 4
                            || candidate.members.containsKey(player) || candidate.pending.containsKey(player)) continue;
                    for (int slot = 1; slot < 4; slot++) {
                        if ((candidate.usedSlots & (1 << slot)) != 0) continue;
                        Point p = new Point(candidate.anchor.x + (slot & 1) * 64, candidate.anchor.z + ((slot >> 1) & 1) * 64);
                        long chunk = ((long) (p.x >> 4) << 32) ^ ((p.z >> 4) & 0xffffffffL);
                        if (attemptedChunks.contains(chunk) || !available(candidate, p) || !tried.add(chunk)) continue;
                        site = candidate;
                        reservation = new Hold(slot, p, System.nanoTime() + TimeUnit.SECONDS.toNanos(45));
                        site.pending.put(player, reservation);
                        return new Location(target, p.x, 69, p.z);
                    }
                }
                return null;
            }
        }

        private boolean available(Site candidate, Point point) {
            for (Point other : candidate.members.values()) if (!point.near(other)) return false;
            for (Hold held : candidate.pending.values()) if (held != reservation && !point.near(held.point)) return false;
            return true;
        }

        public boolean validate(Location loc) {
            synchronized (LandingGroups.this) {
                if (site == null) return true;
                Point point = new Point(loc.getBlockX(), loc.getBlockZ());
                if (generation != epoch || site.members.isEmpty() || System.nanoTime() >= site.end || System.nanoTime() >= reservation.expires
                        || site.pending.get(player) != reservation || !available(site, point)) return false;
                reservation = new Hold(reservation.slot, point, reservation.expires);
                site.pending.put(player, reservation);
                return true;
            }
        }

        public void release() {
            synchronized (LandingGroups.this) {
                if (site != null) site.pending.remove(player, reservation);
                site = null;
                reservation = null;
            }
        }

        public void landed(Location loc) {
            synchronized (LandingGroups.this) {
                expire();
                if (epoch == generation && world.equals(loc.getWorld().getUID())) {
                    Point p = new Point(loc.getBlockX(), loc.getBlockZ());
                    if (site == null) {
                        if (sites.size() < 256) sites.add(new Site(world, player, p));
                    } else if (site.pending.get(player) == reservation && reservation.point.equals(p)) {
                        site.usedSlots |= 1 << reservation.slot;
                        site.members.put(player, p);
                    }
                }
                release();
            }
        }
    }
}
