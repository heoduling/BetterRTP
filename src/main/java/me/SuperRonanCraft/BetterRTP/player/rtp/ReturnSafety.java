package me.SuperRonanCraft.BetterRTP.player.rtp;

import java.util.Set;
import java.util.UUID;
import me.SuperRonanCraft.BetterRTP.references.depends.regionPlugins.RTP_Lands;
import me.SuperRonanCraft.BetterRTP.versions.AsyncHandler;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.util.BoundingBox;

final class ReturnSafety {
    private static final Set<String> DANGER = Set.of("CACTUS", "LAVA", "WATER", "BUBBLE_COLUMN",
            "POWDER_SNOW", "MAGMA_BLOCK", "FIRE", "SOUL_FIRE", "CAMPFIRE", "SOUL_CAMPFIRE",
            "SWEET_BERRY_BUSH", "WITHER_ROSE", "POINTED_DRIPSTONE", "NETHER_PORTAL",
            "END_PORTAL", "END_GATEWAY", "COBWEB", "WATER_CAULDRON", "LAVA_CAULDRON");

    // Inspect the standing player's actual footprint, including slabs and edges.
    // Never synchronously fetch a neighbouring chunk merely to complete a check.
    static boolean allowed(UUID id, Location to) {
        World world = to.getWorld();
        double x = to.getX(), y = to.getY(), z = to.getZ();
        BoundingBox body = new BoundingBox(x - .29999, y + .00001, z - .29999,
                x + .29999, y + 1.8, z + .29999);
        if (body.getMaxY() >= world.getMaxHeight()) return false;
        boolean supported = false;
        for (int bx = (int) Math.floor(body.getMinX()); bx <= Math.floor(body.getMaxX()); bx++) {
            for (int bz = (int) Math.floor(body.getMinZ()); bz <= Math.floor(body.getMaxZ()); bz++) {
                Location column = new Location(world, bx, y, bz);
                if (!AsyncHandler.isOwnedByCurrentRegion(column) || !world.isChunkLoaded(bx >> 4, bz >> 4)
                        || !world.getWorldBorder().isInside(column)) return false;
                for (int by = to.getBlockY() - 1; by <= Math.floor(body.getMaxY()); by++) {
                    Block block = world.getBlockAt(bx, by, bz);
                    if (DANGER.contains(block.getType().name()) || block.isLiquid()
                            || block.getBlockData() instanceof Waterlogged water && water.isWaterlogged()) return false;
                    for (BoundingBox shape : block.getCollisionShape().getBoundingBoxes()) {
                        shape.shift(bx, by, bz);
                        if (body.overlaps(shape)) return false;
                        if (Math.abs(shape.getMaxY() - y) < .0001 && x >= shape.getMinX()
                                && x <= shape.getMaxX() && z >= shape.getMinZ() && z <= shape.getMaxZ())
                            supported = true;
                    }
                }
            }
        }
        return supported && RTP_Lands.canReturn(id, to);
    }
}
