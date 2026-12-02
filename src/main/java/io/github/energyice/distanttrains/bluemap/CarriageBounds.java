package io.github.energyice.distanttrains.bluemap;

import com.simibubi.create.content.contraptions.actors.seat.SeatBlock;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import com.simibubi.create.content.trains.entity.Train;
import io.github.energyice.distanttrains.ServerCarriage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

//The size of each carriage from its blocks, for its box on the map: measured once per carriage, a few per tick.
// Like the client's outer shell (CarriageCache.shellParts), without bogeys, seats and blocks only a block entity
// renderer draws. Server thread only.
final class CarriageBounds {
    private record Key(UUID train, int index) {}

    private final Map<Key, float[]> measured = new HashMap<>();
    private final ArrayDeque<Key> queue = new ArrayDeque<>();
    private final Set<Key> queued = new HashSet<>();

    //Bounds as in RailwayData.Carriage, null until measured. Unknown carriages get queued.
    float[] get(Train train, int index) {
        var key = new Key(train.id, index);
        float[] bounds = measured.get(key);
        if (bounds == null && queued.add(key)) queue.add(key);
        return bounds;
    }

    //shortcut: a carriage that can't be measured (orientation unclear right now) is queued again by the next
    // live update, which costs a lookup per update until it works; fine for the handful that ever fail
    void tick(MinecraftServer server, int perTick) {
        for (int i = 0; i < perTick && !queue.isEmpty(); i++) {
            Key key = queue.poll();
            queued.remove(key);
            var resolved = ServerCarriage.resolve(server, key.train(), key.index());
            if (resolved == null) continue;
            float[] bounds = measure(resolved, origin(resolved));
            if (bounds != null) measured.put(key, bounds);
        }
    }

    //Drops what belongs to trains that no longer exist (disassembled trains come back with new ids)
    void retain(Set<UUID> trains) {
        measured.keySet().removeIf(key -> !trains.contains(key.train()));
    }

    //The middle of the bogeys, where the anchors are centred (as in CarriageCache.bogeyCentre)
    private static Vec3 origin(ServerCarriage.Resolved resolved) {
        Vec3 sum = Vec3.ZERO;
        int bogeys = 0;
        for (var block : resolved.contraption().getBlocks().entrySet()) {
            if (block.getValue().state().getBlock() instanceof AbstractBogeyBlock<?>) {
                sum = sum.add(Vec3.atBottomCenterOf(block.getKey()));
                bogeys++;
            }
        }
        return bogeys == 0 ? Vec3.atBottomCenterOf(BlockPos.ZERO) : sum.scale(1.0 / bogeys);
    }

    private static float[] measure(ServerCarriage.Resolved resolved, Vec3 origin) {
        var blocks = resolved.contraption().getBlocks();
        Direction forward = resolved.forward();
        int fx = forward.getStepX(), fz = forward.getStepZ();

        float[] bounds = {Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE};
        for (var block : blocks.entrySet()) {
            BlockPos pos = block.getKey();
            BlockState state = block.getValue().state();
            var type = state.getBlock();
            if (type instanceof AbstractBogeyBlock<?> || type instanceof SeatBlock) continue;
            boolean door = type instanceof DoorBlock;
            if (!door && state.getRenderShape() != RenderShape.MODEL) continue;
            //Armourer's Workshop: mostly invisible hitbox blocks around its skins (see CarriageCache.hasGeometry)
            if (BuiltInRegistries.BLOCK.getKey(type).getNamespace().equals("armourers_workshop")) continue;
            if (door && state.hasProperty(DoorBlock.OPEN)) state = state.setValue(DoorBlock.OPEN, false);
            AABB box;
            try {
                var shape = state.getShape(EmptyBlockGetter.INSTANCE, pos);
                if (shape.isEmpty()) continue;
                box = shape.bounds();
            } catch (RuntimeException e) {
                //Shapes that need their block entity or world: the whole block
                box = Shapes.block().bounds();
            }
            double x0 = pos.getX() + box.minX - origin.x, x1 = pos.getX() + box.maxX - origin.x;
            double z0 = pos.getZ() + box.minZ - origin.z, z1 = pos.getZ() + box.maxZ - origin.z;
            //along = forward . p, across = (forward x up) . p, as in the client's carriage frame
            include(bounds, 0, fx * x0 + fz * z0, fx * x1 + fz * z1);
            include(bounds, 2, -fz * x0 + fx * z0, -fz * x1 + fx * z1);
            include(bounds, 4, pos.getY() + box.minY - origin.y, pos.getY() + box.maxY - origin.y);
        }
        return bounds[0] > bounds[1] ? null : bounds;
    }

    private static void include(float[] bounds, int axis, double a, double b) {
        bounds[axis] = (float) Math.min(bounds[axis], Math.min(a, b));
        bounds[axis + 1] = (float) Math.max(bounds[axis + 1], Math.max(a, b));
    }
}
