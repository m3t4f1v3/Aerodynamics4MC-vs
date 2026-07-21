package com.aerodynamics4mc.runtime;

import com.aerodynamics4mc.api.AeroWindSample;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.DragController;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

/**
 * The half of the VS bridge that actually imports VS / joml types. Loaded only
 * after {@link VsBridge#available()} confirms VS is on the classpath.
 *
 * Responsibilities:
 *
 *  * Keep the wind field "ship-aware". Every tick we mark all section snapshots
 *    overlapping each ship's expanded worldspace AABB as transient ship-overlays
 *    via {@link AeroServerRuntime#notifyShipOverlaySection}. That re-runs
 *    {@link com.aerodynamics4mc.runtime.AeroServerRuntime#populateMirrorSectionSnapshot}
 *    (which calls {@link VsBridge#augmentSectionWithShipObstacles}), so the
 *    obstacle field tracks the ship's current orientation and position even
 *    while it moves.
 *
 *  * Feed the sampled wind into the VS playtest aerodynamics via each ship's
 *    {@link DragController}. The physics engine owns the surface integration
 *    (drag, lift, rotational drag over the ship's exposed block faces); we only
 *    publish the freestream wind vector at the ship's position under our own
 *    source key. This replaces the old hand-rolled per-face pressure/stagnation/
 *    friction integration that pushed raw forces through a physics-tick
 *    attachment.
 */
final class VsBridgeImpl {
    /**
     * Source key under which our wind contribution is registered with the
     * {@link DragController}. The controller keeps one wind vector per source,
     * so other mods (e.g. weather mods) can contribute winds independently.
     */
    private static final String WIND_SOURCE_KEY = "AERODYNAMICS4MC";
    private static final double MIN_WIND_SPEED = 1.0e-6;
    /** Pad the ship's worldspace AABB by this many blocks when marking sections dirty,
     * so sections the ship is about to enter or just left also get refreshed. */
    private static final int OVERLAY_SECTION_MARGIN_BLOCKS = 16;

    private VsBridgeImpl() {
    }

    static void augmentSectionWithShipObstacles(
        ServerLevel level,
        BlockPos sectionOrigin,
        float[] obstacle,
        int sectionSize
    ) {
        AABB sectionAabb = new AABB(
            sectionOrigin.getX(),
            sectionOrigin.getY(),
            sectionOrigin.getZ(),
            sectionOrigin.getX() + sectionSize,
            sectionOrigin.getY() + sectionSize,
            sectionOrigin.getZ() + sectionSize
        );
        Iterable<Ship> ships = VSGameUtilsKt.getShipsIntersecting(level, sectionAabb);
        BlockPos.MutableBlockPos shipPos = new BlockPos.MutableBlockPos();
        Vector3d cellWorld = new Vector3d();
        Vector3d cellShip = new Vector3d();
        for (Ship ship : ships) {
            Matrix4dc worldToShip = ship.getWorldToShip();
            double minX = Math.max(sectionAabb.minX, ship.getWorldAABB().minX());
            double minY = Math.max(sectionAabb.minY, ship.getWorldAABB().minY());
            double minZ = Math.max(sectionAabb.minZ, ship.getWorldAABB().minZ());
            double maxX = Math.min(sectionAabb.maxX, ship.getWorldAABB().maxX());
            double maxY = Math.min(sectionAabb.maxY, ship.getWorldAABB().maxY());
            double maxZ = Math.min(sectionAabb.maxZ, ship.getWorldAABB().maxZ());
            int xMin = Math.max(0, (int) Math.floor(minX) - sectionOrigin.getX());
            int yMin = Math.max(0, (int) Math.floor(minY) - sectionOrigin.getY());
            int zMin = Math.max(0, (int) Math.floor(minZ) - sectionOrigin.getZ());
            int xMax = Math.min(sectionSize - 1, (int) Math.ceil(maxX) - sectionOrigin.getX());
            int yMax = Math.min(sectionSize - 1, (int) Math.ceil(maxY) - sectionOrigin.getY());
            int zMax = Math.min(sectionSize - 1, (int) Math.ceil(maxZ) - sectionOrigin.getZ());
            if (xMin > xMax || yMin > yMax || zMin > zMax) {
                continue;
            }
            for (int x = xMin; x <= xMax; x++) {
                for (int y = yMin; y <= yMax; y++) {
                    for (int z = zMin; z <= zMax; z++) {
                        int cell = (y * sectionSize + z) * sectionSize + x;
                        if (obstacle[cell] >= 0.5f) {
                            continue;
                        }
                        cellWorld.set(
                            sectionOrigin.getX() + x + 0.5,
                            sectionOrigin.getY() + y + 0.5,
                            sectionOrigin.getZ() + z + 0.5
                        );
                        worldToShip.transformPosition(cellWorld, cellShip);
                        shipPos.set(cellShip.x, cellShip.y, cellShip.z);
                        BlockState shipState = level.getBlockState(shipPos);
                        if (shipState.isAir()) {
                            continue;
                        }
                        VoxelShape shape = shipState.getCollisionShape(level, shipPos);
                        if (shape.isEmpty()) {
                            continue;
                        }
                        obstacle[cell] = 1.0f;
                    }
                }
            }
        }
    }

    static void tickShipWind(MinecraftServer server, VsBridge.WindSampler sampler) {
        for (ServerLevel level : server.getAllLevels()) {
            String levelDimId = VSGameUtilsKt.getDimensionId(level);
            for (Ship ship : VSGameUtilsKt.getAllShips(level)) {
                if (!(ship instanceof LoadedServerShip loaded)) {
                    continue;
                }
                if (!levelDimId.equals(ship.getChunkClaimDimension())) {
                    continue;
                }
                refreshShipObstacleSections(level, loaded);
                pushWindToShip(level, loaded, sampler);
            }
        }
    }

    /** Mark every section the ship currently overlaps (with margin) for live rebuild. */
    private static void refreshShipObstacleSections(ServerLevel level, LoadedServerShip ship) {
        var aabb = ship.getWorldAABB();
        int sectionSize = 16;
        int minX = Math.floorDiv((int) Math.floor(aabb.minX()) - OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        int minY = Math.floorDiv((int) Math.floor(aabb.minY()) - OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        int minZ = Math.floorDiv((int) Math.floor(aabb.minZ()) - OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        int maxX = Math.floorDiv((int) Math.floor(aabb.maxX()) + OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        int maxY = Math.floorDiv((int) Math.floor(aabb.maxY()) + OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        int maxZ = Math.floorDiv((int) Math.floor(aabb.maxZ()) + OVERLAY_SECTION_MARGIN_BLOCKS, sectionSize) * sectionSize;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int sx = minX; sx <= maxX; sx += sectionSize) {
            for (int sy = minY; sy <= maxY; sy += sectionSize) {
                for (int sz = minZ; sz <= maxZ; sz += sectionSize) {
                    cursor.set(sx, sy, sz);
                    AeroServerRuntime.notifyShipOverlaySection(level, cursor.immutable());
                }
            }
        }
    }

    /**
     * Sample the wind field at the ship's worldspace center of mass and publish
     * it to the ship's {@link DragController} under {@link #WIND_SOURCE_KEY}.
     * The playtest aerodynamics in the physics engine turns this freestream
     * wind into drag/lift over the ship's actual geometry on the physics thread.
     */
    private static void pushWindToShip(
        ServerLevel level,
        LoadedServerShip ship,
        VsBridge.WindSampler sampler
    ) {
        DragController drag = ship.getDragController();
        if (drag == null) {
            return;
        }
        Vector3dc comWorld = ship.getKinematics().getPosition();
        Vec3 sampleAt = new Vec3(comWorld.x(), comWorld.y(), comWorld.z());
        AeroWindSample sample = VsBridge.sample(sampler, level, sampleAt);
        Vec3 wind = sample.effectiveVelocity();
        double speed = Math.sqrt(wind.x * wind.x + wind.y * wind.y + wind.z * wind.z);
        if (speed > MIN_WIND_SPEED) {
            drag.setWindDirection(wind.x / speed, wind.y / speed, wind.z / speed, WIND_SOURCE_KEY);
            drag.setWindSpeed(speed, WIND_SOURCE_KEY);
        } else {
            drag.setWindSpeed(0.0, WIND_SOURCE_KEY);
        }
    }
}
