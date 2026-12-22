package me.SuperRonanCraft.BetterRTP.references.rtpinfo;

import java.util.Arrays;
import java.util.Set;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;

/** One candidate chunk. Only accept paths fully demonstrated inside its snapshot. */
public final class LandingTerrain {
    private static final int UNKNOWN = Integer.MIN_VALUE;
    private static final int[] STEPS = {-16, 16, -1, 1};
    private final ChunkSnapshot chunk;
    private final int bottom, top;
    private final Set<String> excluded;
    private final int[] floor = new int[256];
    private final int[] surface = new int[256];
    private byte[] frost;
    private int[] dryRows;
    private int dryColumns;
    private final int[] trunk = new int[256];
    private final int[] queue = new int[256];
    private final int[] visited = new int[256];
    private int scan;
    private boolean covered;
    private String reason = "NO_SAFE_BLOCK";
    private Location secondChoice;

    public LandingTerrain(ChunkSnapshot chunk, int bottom, int top, Set<String> excluded) {
        this.chunk = chunk;
        this.bottom = bottom;
        this.top = top;
        this.excluded = excluded;
    }

    public boolean evaluated() {
        return scan > 0;
    }

    public String reason() {
        return reason;
    }

    public Location secondChoice() {
        return secondChoice;
    }

    private static boolean cold(Material m) {
        return switch (m) {
            case ICE, PACKED_ICE, BLUE_ICE, FROSTED_ICE, SNOW_BLOCK, POWDER_SNOW, SNOW -> true;
            default -> false;
        };
    }

    private static boolean dry(Material material) {
        return switch (material) {
            case SAND, RED_SAND, SANDSTONE, RED_SANDSTONE, TERRACOTTA,
                    WHITE_TERRACOTTA, ORANGE_TERRACOTTA, MAGENTA_TERRACOTTA, LIGHT_BLUE_TERRACOTTA,
                    YELLOW_TERRACOTTA, LIME_TERRACOTTA, PINK_TERRACOTTA, GRAY_TERRACOTTA,
                    LIGHT_GRAY_TERRACOTTA, CYAN_TERRACOTTA, PURPLE_TERRACOTTA, BLUE_TERRACOTTA,
                    BROWN_TERRACOTTA, GREEN_TERRACOTTA, RED_TERRACOTTA, BLACK_TERRACOTTA -> true;
            default -> false;
        };
    }

    private static boolean ground(Material m) {
        return m.isOccluding() && !cold(m) && !m.name().endsWith("_LOG")
                && m != Material.MAGMA_BLOCK && m != Material.CACTUS && m != Material.CAMPFIRE
                && m != Material.SOUL_CAMPFIRE && m != Material.SWEET_BERRY_BUSH;
    }

    private static boolean space(Material m) {
        return m.isAir() || m == Material.SHORT_GRASS || m == Material.TALL_GRASS
                || m == Material.FERN || m == Material.LARGE_FERN
                || m == Material.DANDELION || m == Material.POPPY;
    }

    private Material at(int index, int y) {
        return chunk.getBlockType(index & 15, y, index >> 4);
    }

    private boolean wet(int index, int y) {
        return chunk.getBlockData(index & 15, y, index >> 4) instanceof Waterlogged w && w.isWaterlogged();
    }

    private boolean canopy(int i, int base) {
        if (base + 2 >= top || !at(i, base + 1).name().endsWith("_LOG")
                || !at(i, base + 2).name().endsWith("_LOG"))
            return false;
        for (int y = base + 2; y < Math.min(top, base + 12); y++) {
            for (int step : STEPS) {
                int side = i + step;
                if (adjacent(i, side) && at(side, y).name().endsWith("_LEAVES"))
                    return true;
            }
            if (!at(i, y).name().endsWith("_LOG"))
                return false;
        }
        return false;
    }

    // A column represents its exposed floor, never a cave under an unsuitable surface.
    private void mapSurface() {
        Arrays.fill(floor, UNKNOWN);
        Arrays.fill(trunk, UNKNOWN);
        Arrays.fill(surface, UNKNOWN);
        int ice = 0, water = 0;
        for (int i = 0; i < 256; i++) {
            int high = Math.min(top - 1, chunk.getHighestBlockYAt(i & 15, i >> 4));
            for (int y = high; y >= Math.max(bottom, high - 32); y--) {
                Material m = at(i, y);
                if (space(m) || m.name().endsWith("_LEAVES"))
                    continue;
                surface[i] = y;
                if (dry(m)) {
                    if (dryRows == null) dryRows = new int[16];
                    dryRows[i >> 4] |= 1 << (i & 15);
                    dryColumns++;
                }
                if (cold(m)) {
                    if (frost == null) frost = new byte[256];
                    frost[i] = switch (m) {
                        case ICE, PACKED_ICE, BLUE_ICE, FROSTED_ICE -> 2;
                        default -> 1;
                    };
                    ice++;
                }
                else if (m == Material.WATER || m == Material.LAVA || m == Material.KELP
                        || m == Material.KELP_PLANT || m == Material.SEAGRASS || wet(i, y)) water++;
                else if (m.name().endsWith("_LOG")) {
                    while (y > Math.max(bottom, high - 32) && at(i, y - 1).name().endsWith("_LOG"))
                        y--;
                    if (y > bottom && ground(at(i, y - 1)) && canopy(i, y))
                        trunk[i] = y;
                } else if (ground(m) && y + 2 < top && space(at(i, y + 1)) && space(at(i, y + 2))) {
                    floor[i] = y;
                }
                break;
            }
        }
        covered = ice >= 64 || water >= 128;
        if (ice >= 64) reason = "SNOW_COVER";
        else if (water >= 128) reason = "WATER_COVER";
    }

    private static boolean adjacent(int i, int next) {
        return next >= 0 && next < 256 && Math.abs((i & 15) - (next & 15)) <= 1;
    }

    // Restrict both the numerator and the area to columns in this snapshot.
    private boolean nearIce(int x, int z) {
        if (frost == null) return false;
        int left = Math.max(0, x - 3), right = Math.min(15, x + 3);
        int north = Math.max(0, z - 3), south = Math.min(15, z + 3);
        int count = 0;
        for (int row = north; row <= south; row++) {
            for (int col = left; col <= right; col++) {
                byte value = frost[row * 16 + col];
                if (value == 0) continue;
                int dx = col - x, dz = row - z;
                if (value == 2 && dx * dx + dz * dz <= 4) return true;
                count++;
            }
        }
        return count * 4 >= (right - left + 1) * (south - north + 1);
    }

    // A dry half-chunk alone does not disqualify a grassy landing on the other side.
    private boolean nearDrySurface(int x, int z) {
        if (dryColumns < 128) return false;
        if ((dryRows[z] & (1 << x)) != 0) return true;
        int left = Math.max(0, x - 2), right = Math.min(15, x + 2);
        int north = Math.max(0, z - 2), south = Math.min(15, z + 2);
        int mask = (1 << (right + 1)) - (1 << left);
        int nearby = 0;
        for (int row = north; row <= south; row++)
            nearby += Integer.bitCount(dryRows[row] & mask);
        return nearby * 4 >= (right - left + 1) * (south - north + 1);
    }

    /** Return false to keep searching the original eight columns. Prefer trees even in relaxed mode. */
    public boolean accept(Location loc) {
        int x = loc.getBlockX() & 15, z = loc.getBlockZ() & 15, y = loc.getBlockY();
        if (!evaluated()) {
            mapSurface();
            scan++;
        }
        if (covered)
            return false;
        if (excluded.contains(chunk.getBiome(x, y, z).getKey().toString())) {
            reason = "NEWCOMER_BIOME";
            return false;
        }
        int start = z * 16 + x;
        if (floor[start] != y - 1 || x == 0 || z == 0 || x == 15 || z == 15) {
            reason = "EXPOSED_FLOOR";
            return false;
        }
        if (nearIce(x, z)) {
            reason = "ICE_EDGE";
            return false;
        }
        int exits = 0;
        for (int step : STEPS) {
            int height = floor[start + step];
            if (surface[start + step] < y - 3) {
                reason = "DROP";
                return false;
            }
            if (height != UNKNOWN && Math.abs(height - floor[start]) <= 1)
                exits++;
        }
        if (exits < 2) {
            reason = "NO_EXIT";
            return false;
        }
        int size = 1;
        visited[start] = ++scan;
        queue[0] = start;
        boolean tree = false, route = false;
        for (int n = 0; n < size; n++) {
            int i = queue[n];
            if (Math.abs((i & 15) - x) + Math.abs((i >> 4) - z) >= 6)
                route = true;
            for (int step : STEPS) {
                int next = i + step;
                if (!adjacent(i, next) || visited[next] == scan)
                    continue;
                if (trunk[next] != UNKNOWN && Math.abs(trunk[next] - floor[i] - 1) <= 1)
                    tree = true;
                if (floor[next] == UNKNOWN || Math.abs(floor[next] - floor[i]) > 1)
                    continue;
                if (floor[i] != floor[next] && !space(at(floor[i] < floor[next] ? i : next,
                        Math.min(floor[i], floor[next]) + 3)))
                    continue;
                visited[next] = scan;
                queue[size++] = next;
            }
        }
        if (size < 24 || !route) {
            reason = "NO_WALKABLE_AREA";
            return false;
        }
        if (tree)
            return true;
        if (nearDrySurface(x, z)) {
            reason = "DRY_SURFACE";
            return false;
        }
        if (secondChoice == null)
            secondChoice = loc;
        reason = "NO_REACHABLE_TREE";
        return false;
    }

    /** Region-thread check, including a live fallback and biome at the actual feet Y. */
    public boolean stillSafe(Location loc) {
        Block feet = loc.getBlock();
        Block support = feet.getRelative(0, -1, 0);
        return !excluded.contains(feet.getBiome().getKey().toString())
                && ground(support.getType())
                && !(support.getBlockData() instanceof Waterlogged w && w.isWaterlogged())
                && space(feet.getType()) && space(feet.getRelative(0, 1, 0).getType());
    }
}
