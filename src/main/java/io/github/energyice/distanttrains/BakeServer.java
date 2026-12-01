package io.github.energyice.distanttrains;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.logging.LogUtils;
import com.simibubi.create.Create;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlockEntity;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import io.github.energyice.distanttrains.DistantTrainsNetwork.CarriageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

//Server side of /distanttrains bake: offers every carriage on the rail network to the player, then sends the ones the
// player's client asks for, a few per tick, with a boss bar for progress. Each carriage goes out as Create's own
// spawn data (what any player walking up to the train receives), converted to the client's carriage cache format.
@Mod.EventBusSubscriber(modid = DistantTrains.MOD_ID)
public final class BakeServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    //Vanilla's limit for a custom packet to a client is 1 MiB, leave room for the packet around the data
    private static final int MAX_CARRIAGE_BYTES = 1_000_000;
    //Cosine between a carriage's axis and its anchors needed to tell which way round it is
    private static final double MIN_AGREEMENT = 0.3;

    //What a player has been offered, and what is being sent to them
    private static final Map<UUID, Set<CarriageId>> offered = new HashMap<>();
    private static final Map<UUID, Job> jobs = new HashMap<>();

    private static final class Job {
        final ArrayDeque<CarriageId> queue;
        final int total;
        final ServerBossEvent bar;
        int sent, skipped;

        Job(List<CarriageId> carriages) {
            queue = new ArrayDeque<>(carriages);
            total = carriages.size();
            bar = new ServerBossEvent(Component.translatable("distanttrains.bake.progress", 0, total),
                    BossEvent.BossBarColor.BLUE, BossEvent.BossBarOverlay.PROGRESS);
        }
    }

    private BakeServer() {}

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("distanttrains")
                .then(Commands.literal("bake")
                        .requires(source -> source.hasPermission(DistantTrainsConfig.server().permission.get()))
                        .executes(context -> start(context, false))
                        .then(Commands.literal("force").executes(context -> start(context, true)))
                        .then(Commands.literal("cancel").executes(BakeServer::cancel))));
    }

    private static int start(CommandContext<CommandSourceStack> context, boolean force) throws CommandSyntaxException {
        ServerPlayer player = context.getSource().getPlayerOrException();
        //Plain text: without the mod, the client has no translations for it either
        if (!DistantTrainsNetwork.present(player)) {
            context.getSource().sendFailure(Component.literal("Distant Trains needs to be installed on your client for this."));
            return 0;
        }
        if (jobs.containsKey(player.getUUID())) {
            context.getSource().sendFailure(Component.translatable("distanttrains.bake.running"));
            return 0;
        }
        List<CarriageId> carriages = new ArrayList<>();
        for (Train train : Create.RAILWAYS.trains.values()) {
            for (int i = 0; i < train.carriages.size(); i++) carriages.add(new CarriageId(train.id, i));
        }
        offered.put(player.getUUID(), new HashSet<>(carriages));
        DistantTrainsNetwork.send(player, new DistantTrainsNetwork.Offer(carriages, force));
        context.getSource().sendSuccess(() -> Component.translatable("distanttrains.bake.offered", carriages.size()), false);
        return carriages.size();
    }

    private static int cancel(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        ServerPlayer player = context.getSource().getPlayerOrException();
        Job job = jobs.remove(player.getUUID());
        offered.remove(player.getUUID());
        if (job == null) {
            context.getSource().sendFailure(Component.translatable("distanttrains.bake.idle"));
            return 0;
        }
        job.bar.removeAllPlayers();
        context.getSource().sendSuccess(() -> Component.translatable("distanttrains.bake.cancelled", job.sent), false);
        return job.sent;
    }

    //The client's answer to an offer: only carriages that were offered to this player are accepted
    static void onRequest(ServerPlayer player, List<CarriageId> requested) {
        Set<CarriageId> allowed = offered.remove(player.getUUID());
        if (allowed == null || jobs.containsKey(player.getUUID())) return;
        List<CarriageId> carriages = new ArrayList<>(new LinkedHashSet<>(requested));
        carriages.removeIf(id -> !allowed.contains(id));
        if (carriages.isEmpty()) {
            player.sendSystemMessage(Component.translatable("distanttrains.bake.nothing", allowed.size()));
            return;
        }
        Job job = new Job(carriages);
        job.bar.addPlayer(player);
        jobs.put(player.getUUID(), job);
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || jobs.isEmpty()) return;
        MinecraftServer server = event.getServer();
        int perTick = DistantTrainsConfig.server().perTick.get();
        for (var iterator = jobs.entrySet().iterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            Job job = entry.getValue();
            if (player == null) {
                job.bar.removeAllPlayers();
                iterator.remove();
                continue;
            }
            for (int n = 0; n < perTick && !job.queue.isEmpty(); n++) {
                CarriageId id = job.queue.poll();
                byte[] data = pack(server, id);
                if (data == null) {
                    job.skipped++;
                    continue;
                }
                DistantTrainsNetwork.send(player, new DistantTrainsNetwork.Carriage(id, data));
                job.sent++;
            }
            int done = job.sent + job.skipped;
            job.bar.setProgress((float) done / job.total);
            job.bar.setName(Component.translatable("distanttrains.bake.progress", done, job.total));
            if (job.queue.isEmpty()) {
                job.bar.removeAllPlayers();
                iterator.remove();
                player.sendSystemMessage(Component.translatable("distanttrains.bake.done", job.sent, job.skipped));
            }
        }
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        offered.remove(event.getEntity().getUUID());
        Job job = jobs.remove(event.getEntity().getUUID());
        if (job != null) job.bar.removeAllPlayers();
    }

    //A carriage as compressed carriage cache data, null if it can't be sent (gone, between dimensions, too big)
    private static byte[] pack(MinecraftServer server, CarriageId id) {
        try {
            CompoundTag tag = carriageTag(server, id);
            if (tag == null) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(tag, bytes);
            if (bytes.size() > MAX_CARRIAGE_BYTES) {
                LOGGER.warn("Carriage {} of train {} is too big to send ({} bytes)", id.index(), id.train(), bytes.size());
                return null;
            }
            return bytes.toByteArray();
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Couldn't send carriage {} of train {}", id.index(), id.train(), e);
            return null;
        }
    }

    //The same data CarriageCache.capture stores on the client: palette, blocks, block entity data, leading direction
    private static CompoundTag carriageTag(MinecraftServer server, CarriageId id) {
        Train train = Create.RAILWAYS.trains.get(id.train());
        if (train == null || id.index() < 0 || id.index() >= train.carriages.size()) return null;
        Carriage carriage = train.carriages.get(id.index());
        var dimensions = carriage.getPresentDimensions();
        if (dimensions.size() != 1) return null;
        var level = server.getLevel(dimensions.get(0));
        var dimensional = carriage.getDimensionalIfPresent(dimensions.get(0));
        if (level == null || dimensional == null || dimensional.rotationAnchors.either(Objects::isNull)) return null;

        CarriageContraptionEntity entity = carriage.anyAvailableEntity();
        if (entity == null) {
            //Not loaded: a detached copy from its saved data, turned to where its anchors are now
            CompoundTag saved = carriage.write(new DimensionPalette()).getCompound("Entity");
            if (saved.isEmpty()) return null;
            if (!(EntityType.create(saved, level).orElse(null) instanceof CarriageContraptionEntity detached)) return null;
            dimensional.alignEntity(detached);
            entity = detached;
        }
        if (!(entity.getContraption() instanceof CarriageContraption contraption)) return null;

        //Which way round the carriage is: its assembly axis in the world against its leading direction
        Vec3 forward = dimensional.rotationAnchors.getFirst().subtract(dimensional.rotationAnchors.getSecond());
        Direction along = contraption.getAssemblyDirection();
        Vec3 bogey = Vec3.atBottomCenterOf(BlockPos.ZERO);
        Vec3 alongWorld = entity.toGlobalVector(bogey.add(Vec3.atLowerCornerOf(along.getNormal())), 1)
                .subtract(entity.toGlobalVector(bogey, 1));
        double agreement = alongWorld.normalize().dot(forward.normalize());
        if (Math.abs(agreement) < MIN_AGREEMENT || Double.isNaN(agreement)) return null;
        if (agreement < 0) along = along.getOpposite();

        //Create's spawn data: block entities as their update tags, what clients receive anyway
        CompoundTag blocks = contraption.writeNBT(true).getCompound("Blocks");
        ListTag palette = blocks.getList("Palette", Tag.TAG_COMPOUND);
        ListTag blockList = blocks.getList("BlockList", Tag.TAG_COMPOUND);
        if (blockList.isEmpty()) return null;

        CompoundTag tag = new CompoundTag();
        tag.putInt("format", CarriageCache.FORMAT);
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
