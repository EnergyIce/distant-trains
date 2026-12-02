package io.github.energyice.distanttrains.link;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlockEntity;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

//A carriage's blocks as the server sends them to a client: the format of Distant Trains' carriage cache (palette,
// blocks, block entity data, leading direction), gzipped NBT. Used by /distanttrains bake and the BlueMap overlay.
public final class CarriageData {
    private static final Logger LOGGER = LogUtils.getLogger();
    //Version of the data, the client's carriage cache only reads its own
    public static final int FORMAT = 4;
    //Vanilla's limit for a custom packet to a client is 1 MiB, leave room for the packet around the data
    private static final int MAX_BYTES = 1_000_000;

    private CarriageData() {}

    //A carriage as compressed carriage cache data, null if it can't be sent (gone, between dimensions, too big)
    public static byte[] pack(MinecraftServer server, CarriageId id) {
        try {
            CompoundTag tag = carriageTag(server, id);
            if (tag == null) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(tag, bytes);
            if (bytes.size() > MAX_BYTES) {
                LOGGER.warn("Carriage {} of train {} is too big to send ({} bytes)", id.index(), id.train(), bytes.size());
                return null;
            }
            return bytes.toByteArray();
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Couldn't send carriage {} of train {}", id.index(), id.train(), e);
            return null;
        }
    }

    //The same data Distant Trains' CarriageCache.capture stores on the client
    private static CompoundTag carriageTag(MinecraftServer server, CarriageId id) {
        var resolved = ServerCarriage.resolve(server, id.train(), id.index());
        if (resolved == null) return null;
        Carriage carriage = resolved.carriage();
        CarriageContraption contraption = resolved.contraption();
        Direction along = resolved.forward();

        //Create's spawn data: block entities as their update tags, what clients receive anyway
        CompoundTag blocks = contraption.writeNBT(true).getCompound("Blocks");
        ListTag palette = blocks.getList("Palette", Tag.TAG_COMPOUND);
        ListTag blockList = blocks.getList("BlockList", Tag.TAG_COMPOUND);
        if (blockList.isEmpty()) return null;

        CompoundTag tag = new CompoundTag();
        tag.putInt("format", FORMAT);
        tag.putInt("forward", along.get3DDataValue());
        tag.put("palette", palette.copy());
        long[] positions = new long[blockList.size()];
        int[] states = new int[blockList.size()];
        ListTag entities = new ListTag();
        var blockLookup = BuiltInRegistries.BLOCK.asLookup();
        for (int i = 0; i < blockList.size(); i++) {
            CompoundTag block = blockList.getCompound(i);
            positions[i] = block.getLong("Pos");
            states[i] = block.getInt("State");
            CompoundTag data = block.contains("Data", Tag.TAG_COMPOUND) ? block.getCompound("Data").copy() : null;
            //Bogeys show the train's own bogey data, like on the client
            if (states[i] >= 0 && states[i] < palette.size()
                    && NbtUtils.readBlockState(blockLookup, palette.getCompound(states[i])).getBlock() instanceof AbstractBogeyBlock<?>) {
                CarriageBogey carriageBogey = positions[i] == BlockPos.ZERO.asLong() ? carriage.leadingBogey() : carriage.trailingBogey();
                if (carriageBogey != null && carriageBogey.bogeyData != null) {
                    if (data == null) data = new CompoundTag();
                    data.put(AbstractBogeyBlockEntity.BOGEY_DATA_KEY, carriageBogey.bogeyData.copy());
                }
            }
            if (data == null) continue;
            CompoundTag entry = new CompoundTag();
            entry.putLong("pos", positions[i]);
            entry.put("data", data);
            //Update tags go through the client update path when restored, "Legacy" blocks carry their saved data
            entry.putBoolean("update", !block.contains("Legacy"));
            entities.add(entry);
        }
        tag.putLongArray("blocks", positions);
        tag.putIntArray("states", states);
        tag.put("entities", entities);
        return tag;
    }
}
