package me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins;

import me.SuperRonanCraft.BetterRTP.BetterRTP;
import me.SuperRonanCraft.BetterRTP.references.rtpinfo.OwnerTime;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import me.angeschossen.lands.api.events.*;
import me.angeschossen.lands.api.land.ChunkCoordinate;
import me.angeschossen.lands.api.land.Land;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.*;

/** Read Lands collections on the global scheduler. Each event patches the active
 * index and the in-progress copy. Ordinary changes never invalidate distant sites. */
public final class LandsBuffer implements Listener {
    private record Cell(UUID world, int x, int z) {}
    private record Claim(int x, int z, Land land) {}
    private record Source(Land land, World world) {}
    private static final int LANDS_PER_TICK = 64, CHUNKS_PER_TICK = 1024;
    private static final int COUNTS_PER_TICK = 1024;

    // All access to the maps is serialized by LandsBuffer. No Lands calls or
    // player-time queries occur under this lock. Each bucket covers 8 x 8 chunks.
    private static final class Grid {
        final Map<Long, List<Claim>> buckets = new HashMap<>();
        final Map<Land, Set<Long>> byLand = new IdentityHashMap<>();
        long revision;

        void set(int x, int z, Land land) {
            long key = key(x >> 3, z >> 3);
            List<Claim> bucket = buckets.get(key);
            if (bucket != null) {
                for (Iterator<Claim> it = bucket.iterator(); it.hasNext();) {
                    Claim old = it.next();
                    if (old.x != x || old.z != z) continue;
                    if (old.land == land) return;
                    it.remove();
                    var previous = byLand.get(old.land);
                    previous.remove(key(x, z));
                    if (previous.isEmpty()) byLand.remove(old.land);
                    revision++;
                    break;
                }
                if (land == null && bucket.isEmpty()) buckets.remove(key);
            }
            if (land == null) return;
            if (bucket == null) {
                bucket = new ArrayList<>();
                buckets.put(key, bucket);
            }
            bucket.add(new Claim(x, z, land));
            byLand.computeIfAbsent(land, ignored -> new HashSet<>()).add(key(x, z));
            revision++;
        }

        Land at(int x, int z) {
            var bucket = buckets.get(key(x >> 3, z >> 3));
            if (bucket != null)
                for (Claim c : bucket) if (c.x == x && c.z == z) return c.land;
            return null;
        }
    }

    private static final class Index {
        final Map<UUID, Grid> grids = new HashMap<>();
        final List<Source> sources = new ArrayList<>();
        int cursor;

        Grid grid(UUID world) {
            return grids.computeIfAbsent(world, ignored -> new Grid());
        }
    }

    private static final class Build {
        final Index next = new Index();
        final Set<Cell> patched = new HashSet<>();
        final Map<Cell, Set<Land>> removed = new HashMap<>();
        final List<World> worlds;
        final Iterator<Land> lands;
        int worldIndex;
        Land land;
        UUID world;
        Iterator<ChunkCoordinate> chunks = Collections.emptyIterator();

        Build(List<World> worlds, Iterator<Land> lands) {
            this.worlds = worlds;
            this.lands = lands;
            for (World w : worlds) next.grid(w.getUID());
        }

        boolean skip(UUID world, int x, int z, Land source) {
            if (patched.isEmpty() && removed.isEmpty()) return false;
            Cell cell = new Cell(world, x, z);
            Set<Land> excluded = removed.get(cell);
            return patched.contains(cell) || (excluded != null && excluded.contains(source));
        }
    }

    private final BetterRTP plugin;
    private volatile boolean closed;
    private volatile Set<String> worlds = Set.of();
    private Index active;
    private Build building;
    private boolean requested;
    private int ticks, retryAt, nextWarning;
    private long epoch;

    public LandsBuffer(BetterRTP plugin) {
        this.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        if (!listen("land.create.LandPostCreateEvent")) listen("LandCreateEvent");
        listen("land.claiming.LandMergeEvent");
        listen("land.claiming.selection.LandClaimSelectionEvent");
        listen("land.claiming.selection.LandUnclaimSelectionEvent");
        AsyncHandler.syncLater(this::tick, 1);
    }

    public synchronized void reload(Set<String> worlds) {
        epoch++;
        this.worlds = Set.copyOf(worlds);
        active = null;
        building = null;
        requested = true;
        retryAt = 0;
    }

    public boolean isClosed() { return closed; }

    public synchronized boolean ready(World world) {
        return !closed && active != null && active.grids.containsKey(world.getUID());
    }

    public void close() {
        closed = true;
        reload(Set.of());
        HandlerList.unregisterAll(this);
    }

    @EventHandler public void disable(PluginDisableEvent e) {
        if ("Lands".equals(e.getPlugin().getName())) close();
    }
    @EventHandler public void load(WorldLoadEvent e) {
        if (worlds.contains(e.getWorld().getName())) refresh();
    }
    @EventHandler(ignoreCancelled = true) public void unload(WorldUnloadEvent e) {
        if (worlds.contains(e.getWorld().getName())) {
            synchronized (this) {
                epoch++;
                if (active != null) active.grids.remove(e.getWorld().getUID());
                building = null;
                requested = true;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void claim(ChunkPostClaimEvent e) {
        if (e == null || e.getWorld() == null) {
            refresh();
            return;
        }
        World world = e.getWorld().getWorld();
        if (world != null && worlds.contains(world.getName()))
            patch(new Cell(world.getUID(), e.getX(), e.getZ()), e.getLand(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void remove(ChunkDeleteEvent e) {
        World world = e.getWorld();
        if (world == null || !worlds.contains(world.getName())) return;
        Land land = e.getLand();
        Cell cell = new Cell(world.getUID(), e.getX(), e.getZ());
        // A cancellable pre-delete is not proof of removal. Keep protection until
        // Lands confirms, and never remove a replacement land at the coordinate.
        AsyncHandler.syncLater(() -> {
            if (closed) return;
            try {
                if (!land.hasChunk(world, cell.x, cell.z)) patch(cell, null, land);
            } catch (RuntimeException | LinkageError error) {
                refresh();
                plugin.getLogger().warning("Lands unclaim verification failed: " + error);
            }
        }, 2);
    }

    private synchronized void patch(Cell cell, Land land, Land removed) {
        if (closed) return;
        Grid grid = active == null ? null : active.grids.get(cell.world);
        if (grid != null && (removed == null || grid.at(cell.x, cell.z) == removed))
            grid.set(cell.x, cell.z, land);
        if (building == null) return;
        Grid next = building.next.grids.get(cell.world);
        if (next == null) return;
        if (removed == null) {
            building.patched.add(cell);
            next.set(cell.x, cell.z, land);
            return;
        }

        // A delayed unclaim only excludes that Land. A blank staging cell may
        // still be waiting for its successor to be copied.
        building.removed.computeIfAbsent(cell, ignored ->
                Collections.newSetFromMap(new IdentityHashMap<>(1))).add(removed);
        Land current = next.at(cell.x, cell.z);
        if (current != null && current != removed) return;
        Land successor = grid == null ? null : grid.at(cell.x, cell.z);
        next.set(cell.x, cell.z, successor);
        if (successor == null) building.patched.remove(cell);
        else building.patched.add(cell);
    }

    // A transfer needs no copy. Claims hold the main Land, never a cached owner UUID.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void delete(LandDeleteEvent e) { refresh(); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void clearClaims(me.angeschossen.lands.api.events.land.claiming.LandUnclaimAllEvent e) { refresh(); }

    private boolean listen(String name) {
        try {
            var event = Class.forName("me.angeschossen.lands.api.events." + name, false,
                    Land.class.getClassLoader()).asSubclass(Event.class);
            Bukkit.getPluginManager().registerEvent(event, this, EventPriority.MONITOR,
                    (listener, change) -> refresh(), plugin, true);
            return true;
        } catch (ClassNotFoundException absent) {
            return false;
        }
    }

    private synchronized void refresh() { requested = true; }

    private void tick() {
        if (closed) return;
        try {
            if (!worlds.isEmpty() && ++ticks >= retryAt) {
                if (ticks % 1200 == 0) refresh();
                advance();
            }
        } catch (RuntimeException | LinkageError error) {
            synchronized (this) {
                building = null;
                requested = true;
                retryAt = ticks + 5;
            }
            if (plugin != null && ticks >= nextWarning) {
                nextWarning = ticks + 1200;
                plugin.getLogger().warning("Retrying Lands index update: " + error);
            }
        } finally {
            if (!closed) AsyncHandler.syncLater(this::tick, worlds.isEmpty() ? 20 : 1);
        }
    }

    private void advance() {
        Build work;
        Index current;
        boolean start;
        long version;
        synchronized (this) {
            version = epoch;
            work = building;
            current = active;
            start = work == null && requested;
            if (start) requested = false;
        }
        if (start) {
            var selected = worlds.stream().map(Bukkit::getWorld).filter(Objects::nonNull).toList();
            Iterator<Land> lands = RTP_Lands.readApi().getLands().iterator();
            work = new Build(selected, lands);
            synchronized (this) {
                if (closed || version != epoch) return;
                building = work;
            }
        }
        if (work != null) copySlice(work);
        if (current != null) checkSizes(current);
    }

    // Some programmatic claims emit no event. Check at most 1,024 sizes per tick
    // on the global scheduler. Repair a small land locally, even during a bulk copy.
    private void checkSizes(Index current) {
        int size = current.sources.size();
        int repairs = CHUNKS_PER_TICK;
        // Large worlds can be scanned over more ticks if the global scheduler is busy.
        long deadline = System.nanoTime() + 1_000_000;
        for (int i = 0; i < Math.min(size, COUNTS_PER_TICK); i++) {
            if (i > 0 && (i & 63) == 0 && System.nanoTime() >= deadline) return;
            if (current.cursor >= size) current.cursor = 0;
            Source src = current.sources.get(current.cursor++);
            UUID world = src.world.getUID();
            Grid grid;
            long revision;
            int known;
            synchronized (this) {
                if (active != current) return;
                grid = current.grids.get(world);
                if (grid == null) continue;
                revision = grid.revision;
                known = grid.byLand.getOrDefault(src.land, Set.of()).size();
            }
            Collection<ChunkCoordinate> chunks = src.land.getChunks(src.world);
            int count = chunks == null ? 0 : chunks.size();
            if (known == count) continue;
            int cost = Math.max(count, known);
            if (cost > CHUNKS_PER_TICK) {
                synchronized (this) {
                    if (building == null) requested = true;
                }
                continue;
            }
            if (cost > repairs) {
                current.cursor--;
                return;
            }
            repairs -= cost;
            Set<Long> actual = new HashSet<>();
            if (chunks != null)
                for (ChunkCoordinate c : chunks) actual.add(key(c.getX(), c.getZ()));
            synchronized (this) {
                // A concurrent event wins over the sampled collection.
                if (active != current || grid.revision != revision) continue;
                var before = grid.byLand.getOrDefault(src.land, Set.of());
                for (long coord : new ArrayList<>(before)) {
                    if (!actual.contains(coord))
                        patch(new Cell(world, (int) (coord >> 32), (int) coord), null, src.land);
                }
                for (long coord : actual) {
                    if (!before.contains(coord))
                        patch(new Cell(world, (int) (coord >> 32), (int) coord), src.land, null);
                }
            }
        }
    }

    private void copySlice(Build work) {
        int sources = LANDS_PER_TICK, cells = CHUNKS_PER_TICK;
        while (cells > 0) {
            if (!work.chunks.hasNext()) {
                if (work.land == null || work.worldIndex == work.worlds.size()) {
                    if (work.worlds.isEmpty() || !work.lands.hasNext()) {
                        synchronized (this) {
                            if (building == work && !closed) {
                                active = work.next;
                                building = null;
                            }
                        }
                        return;
                    }
                    if (sources-- == 0) return;
                    work.land = work.lands.next();
                    work.worldIndex = 0;
                }
                World world = work.worlds.get(work.worldIndex++);
                work.world = world.getUID();
                work.next.sources.add(new Source(work.land, world));
                Collection<ChunkCoordinate> chunks = work.land.getChunks(world);
                work.chunks = chunks == null ? Collections.emptyIterator() : chunks.iterator();
                continue;
            }
            ChunkCoordinate c = work.chunks.next();
            int x = c.getX(), z = c.getZ();
            synchronized (this) {
                if (building != work) return;
                if (!work.skip(work.world, x, z, work.land))
                    work.next.grids.get(work.world).set(x, z, work.land);
            }
            cells--;
        }
    }

    private static long key(int x, int z) {
        return ((long)x << 32) ^ (z & 0xffffffffL);
    }

    static double distance(double point, int chunk) {
        double low = chunk * 16.0;
        return Math.max(0, Math.max(low - point, point - low - 16));
    }

    public String reject(Location loc, int radius, long limit, OwnerTime.Budget budget) {
        int x = loc.getBlockX(), z = loc.getBlockZ();
        Set<Land> nearby = Collections.newSetFromMap(new IdentityHashMap<>(4));
        synchronized (this) {
            if (!ready(loc.getWorld())) return "LANDS_INDEX_PENDING";
            Grid grid = active.grids.get(loc.getWorld().getUID());
            for (int bx = (x - radius) >> 7; bx <= (x + radius) >> 7; bx++) {
                for (int bz = (z - radius) >> 7; bz <= (z + radius) >> 7; bz++) {
                    List<Claim> claims = grid.buckets.get(key(bx, bz));
                    if (claims == null) continue;
                    for (Claim c : claims) {
                        double dx = distance(x + .5, c.x), dz = distance(z + .5, c.z);
                        if (dx * dx + dz * dz < radius * radius) nearby.add(c.land);
                    }
                }
            }
        }
        try {
            for (Land land : nearby)
                if (budget.avoid(plugin.getOwnerTime(), land.getOwnerUID(), limit)) return "LANDS_OWNER_BUFFER";
            return null;
        } catch (RuntimeException | LinkageError error) {
            throw new RTP_Lands.Unavailable(error);
        }
    }
}
