package io.github.energyice.distanttrains;

import com.mojang.blaze3d.systems.RenderSystem;
import io.github.energyice.distanttrains.link.CarriageData;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.platform.NativeImage;
import com.simibubi.create.content.contraptions.actors.seat.SeatBlock;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.phys.AABB;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import com.mojang.logging.LogUtils;
import com.simibubi.create.CreateClient;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlockEntity;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import com.simibubi.create.foundation.blockEntity.SyncedBlockEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.model.data.ModelData;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.ToIntFunction;

//Create only sends a carriage's blocks while its entity is loaded. Each carriage seen once is stored on disk
// (.minecraft/distanttrains/carriages/<train>-<index>.nbt) and baked into GPU buffers of its real block models, for
// drawing it far away. Train ids are unique, so one folder serves every server and world; a reassembled train gets
// a new id.
final class CarriageCache {
    private static final Logger LOGGER = LogUtils.getLogger();
    //2: with block entity data. 3: orientation only taken from settled entities (some format 2 files face the wrong
    // way). Older files are ignored, those carriages show as boxes until seen again.
    // 4: block entities from Create's client contraption, bogeys with the train's bogey data.
    static final int FORMAT = CarriageData.FORMAT;
    //Ticks a carriage entity exists before it's captured: Create aligns it to its track after it loads
    private static final int SETTLE_TICKS = 20;
    //Cosine between the carriage's axis and the train map's direction needed to tell which way round it is (60°)
    private static final double MIN_AGREEMENT = 0.5;
    private static final Model NONE = new Model(null, Vec3.ZERO, Direction.NORTH, null);
    //Full detail is freed after keepLoadedMinutes without being drawn, the shell then still shows. The whole model goes
    // after this many times that, coming back means reading and working it out again.
    private static final int MODEL_KEEP_FACTOR = 3;
    //Milliseconds until something that failed is tried again, and how often full detail is tried
    private static final long RETRY = 30_000;
    private static final int MAX_FAILURES = 3;
    //Stands for a file that is there but couldn't be read (no format, so nothing can be built from it)
    private static final CompoundTag UNREADABLE = new CompoundTag();
    //Frame time bakes may take, once the first bake of a frame started. At least one bake per frame within the budget.
    private static final long FRAME_BAKE_NANOS = 2_000_000;
    //Packed light for everything baked: full sky light, no block light. No light data exists out there.
    private static final int DAYLIGHT = LightTexture.pack(0, 15);
    //Mixed into a block's colour as far as its texture is see-through, so glass reads as a dark window
    private static final int WINDOW = 0x2E3A46;
    private static final BufferBuilder shellBuilder = new BufferBuilder(256);

    //buffers: L0, the carriage's blocks per render layer, in contraption coordinates. origin: middle of its anchors in
    // contraption coordinates, forward: the contraption direction pointing to its leading end. shell: the lower detail
    // levels, computed in the background (see CarriageShell), uploaded when first needed.
    // Only what is drawn stays in memory: full detail goes when it wasn't drawn for a while, the whole model
    // when it wasn't drawn at all for longer (see sweep), unless the train is close by (see keep). The blocks themselves aren't kept, full detail reads them
    // from disk again when it's needed.
    static final class Model {
        final Vec3 origin;
        final Direction forward;
        private final Key key;
        //Null once it became the shell
        private CompletableFuture<CarriageShell.Data> analysis;
        private Shell shell;
        private Map<RenderType, VertexBuffer> buffers;
        //Full detail on its way: the stored blocks being read, then their block models tesselated in the background
        private CompletableFuture<CompoundTag> source;
        private Tesselation tesselation;
        private long lastUse = Util.getMillis(), lastFullDetailUse, retryAt;
        private int failures;
        //Skins it was built without because they took too long
        private final Set<String> missingSkins = new HashSet<>();

        Model(Key key, Vec3 origin, Direction forward, CompletableFuture<CarriageShell.Data> analysis) {
            this.key = key;
            this.origin = origin;
            this.forward = forward;
            this.analysis = analysis;
        }

        //Full detail (L0), null until it's ready: read from disk, block models tesselated in the background, then
        // block entity renderers recorded and uploaded within the bake budget. Empty if there is nothing to draw.
        Map<RenderType, VertexBuffer> fullDetail() {
            lastFullDetailUse = Util.getMillis();
            if (buffers != null) return buffers;
            if (lastFullDetailUse < retryAt) return null;
            if (tesselation == null) {
                if (source == null) source = stored(key);
                if (!source.isDone() || !canBake() || !Aw.ready(source.join()) || !takeBake()) return null;
                CompoundTag tag = source.join();
                Parsed parsed = parse(tag);
                source = null;
                if (parsed == null) return failed();
                missingSkins.addAll(Aw.missing(tag));
                tesselation = tesselate(parsed.level());
                return null;
            }
            if (!tesselation.blocks().isDone() || !takeBake()) return null;
            buffers = tesselation.upload();
            tesselation = null;
            return buffers == null ? failed() : buffers;
        }

        //Tried again later, a few times: what went wrong may have been a one-off
        private Map<RenderType, VertexBuffer> failed() {
            retryAt = Util.getMillis() + RETRY;
            return ++failures < MAX_FAILURES ? null : (buffers = Map.of());
        }

        private void releaseFullDetail() {
            if (buffers != null) buffers.values().forEach(VertexBuffer::close);
            buffers = null;
            source = null;
            if (tesselation != null) tesselation.blocks().cancel(false);
            tesselation = null;
        }

        //The lower detail levels, null while the analysis runs (or found nothing to show)
        Shell shell() {
            if (shell == null && analysis != null && analysis.isDone() && takeBake()) {
                CarriageShell.Data data = analysis.getNow(null);
                shell = data == null ? Shell.EMPTY : Shell.upload(data);
                analysis = null;
            }
            return shell == Shell.EMPTY ? null : shell;
        }

        void close() {
            releaseFullDetail();
            if (shell != null) shell.close();
            if (analysis != null) analysis.cancel(false);
        }
    }

    //l1, l2: buffers per render type in carriage frame coordinates (see DistantTrainRenderer.frameView). bounds and
    // faceColours: the L3 box, see CarriageShell.Data.
    record Shell(Map<RenderType, VertexBuffer> l1, Map<RenderType, VertexBuffer> l2, ResourceLocation texture,
                 ResourceLocation glowTexture, float[] bounds, int[] faceColours, int[] glowColours) {
        private static final Shell EMPTY = new Shell(Map.of(), Map.of(), null, null, null, null, null);

        private static Shell upload(CarriageShell.Data data) {
            shellBuilder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_LIGHTMAP);
            float[] l1 = data.l1();
            for (int q = 0; q < data.l1Colours().length; q++) {
                int rgb = data.l1Colours()[q];
                //The top byte: the light it glows with
                int light = LightTexture.pack(rgb >>> 24, 15);
                for (int n = q * 12; n < q * 12 + 12; n += 3) {
                    shellBuilder.vertex(l1[n], l1[n + 1], l1[n + 2]).color((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, 255)
                            .uv2(light).endVertex();
                }
            }
            //Flat colours with fog and day light: the leash shader, without its texture and culling
            Map<RenderType, VertexBuffer> l1Buffers = upload(RenderType.leash(), shellBuilder);

            Map<RenderType, VertexBuffer> l2Buffers = new LinkedHashMap<>();
            ResourceLocation texture = picture(data, data.image(), DAYLIGHT, l2Buffers);
            ResourceLocation glowTexture = data.glow() == null ? null
                    : picture(data, data.glow(), LightTexture.pack(15, 15), l2Buffers);
            return new Shell(l1Buffers, l2Buffers, texture, glowTexture, data.bounds(), data.faceColours(), data.glowColours());
        }

        //The outline with one of its pictures, in one light
        private static ResourceLocation picture(CarriageShell.Data data, int[] pixels, int light,
                                                Map<RenderType, VertexBuffer> output) {
            NativeImage image = new NativeImage(data.imageWidth(), data.imageHeight(), true);
            for (int y = 0; y < data.imageHeight(); y++) {
                for (int x = 0; x < data.imageWidth(); x++) image.setPixelRGBA(x, y, pixels[y * data.imageWidth() + x]);
            }
            ResourceLocation texture = new ResourceLocation(DistantTrains.MOD_ID, "impostor/" + UUID.randomUUID());
            Minecraft.getInstance().getTextureManager().register(texture, new ImpostorTexture(image));
            shellBuilder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP);
            float[] l2 = data.l2();
            for (int n = 0; n < l2.length; n += 5) {
                shellBuilder.vertex(l2[n], l2[n + 1], l2[n + 2]).color(255, 255, 255, 255).uv(l2[n + 3], l2[n + 4])
                        .uv2(light).endVertex();
            }
            //A texture with fog and light, see-through pixels dropped: the text shader. Opaque pixels only, so
            // its blending changes nothing.
            output.putAll(upload(RenderType.text(texture), shellBuilder));
            return texture;
        }

        private static Map<RenderType, VertexBuffer> upload(RenderType type, BufferBuilder builder) {
            var rendered = builder.endOrDiscardIfEmpty();
            if (rendered == null) return Map.of();
            VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(rendered);
            VertexBuffer.unbind();
            return Map.of(type, buffer);
        }

        private void close() {
            l1.values().forEach(VertexBuffer::close);
            l2.values().forEach(VertexBuffer::close);
            if (texture != null) Minecraft.getInstance().getTextureManager().release(texture);
            if (glowTexture != null) Minecraft.getInstance().getTextureManager().release(glowTexture);
        }
    }

    private record Key(UUID train, int index) {}

    //Render thread only
    private static final Map<Key, Model> models = new HashMap<>();
    private static final Map<Key, CompletableFuture<CompoundTag>> loading = new HashMap<>();
    private static final Map<Key, CompoundTag> pending = new HashMap<>();
    //Carriages handed to the disk but not written yet, for reading them back in the meantime
    private static final Map<Key, CompoundTag> writing = new HashMap<>();
    private static final Set<Key> captured = new HashSet<>();
    //When to read a file again that couldn't be read
    private static final Map<Key, Long> rereadAt = new HashMap<>();
    private static final Map<RenderType, BufferBuilder> builders = new LinkedHashMap<>();
    //The tesselation thread's own
    private static final Map<RenderType, BufferBuilder> tesselationBuilders = new HashMap<>();
    //Bakes (preparing a carriage, its full detail, uploading its lower levels) take milliseconds on the render thread. They are paid from a
    // budget that refills at bakesPerSecond, whatever the frame rate, so at the start of a session, when every train
    // is new and LOD mods load their terrain too, they can't take over the frame.
    private static double bakeBudget;
    private static long frameBakeStart, nextSweep;
    //Whether a train had to wait for the budget since the last frame started
    private static boolean waiting;
    //The analysis for the lower levels: one thread at the lowest priority, so it takes at most one core and yields to
    // the game and LOD mods
    private static final ExecutorService analysisThread = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Create: Distant Trains carriage analysis");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    //Block models of full detail, tesselated like the game's chunk builders do it: off the render thread, at a
    // priority that lets a carriage coming closer get its details in time
    private static final ExecutorService tesselationThread = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Create: Distant Trains carriage tesselation");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });

    private CarriageCache() {}

    //seconds: since the previous frame. Returns whether it's time to call keep for the trains close by, once a second.
    static boolean startFrame(double seconds) {
        int perSecond = DistantTrainsConfig.client().bakesPerSecond.get();
        //At most one second's worth saved up, and FRAME_BAKE_NANOS of it per frame: zooming in turns many carriages
        // detailed at once, spending all of it in one frame was a freeze
        bakeBudget = Math.min(perSecond, bakeBudget + seconds * perSecond);
        frameBakeStart = 0;
        waiting = false;
        if (CarriageLighting.changed) {
            CarriageLighting.changed = false;
            models.values().forEach(Model::close);
            models.clear();
        }
        //Built again, now with that skin
        Set<String> late = Aw.arrivedLate();
        if (!late.isEmpty()) {
            models.values().removeIf(model -> {
                if (Collections.disjoint(model.missingSkins, late)) return false;
                model.close();
                return true;
            });
        }
        long now = Util.getMillis();
        if (now < nextSweep) return false;
        nextSweep = now + 1000;
        sweep(now);
        return true;
    }

    //Keeps what is loaded of a train as if it had just been drawn
    static void keep(UUID train, int carriages) {
        long now = Util.getMillis();
        for (int i = 0; i < carriages; i++) {
            Model model = models.get(new Key(train, i));
            if (model == null || model == NONE) continue;
            model.lastUse = now;
            if (model.buffers != null || model.tesselation != null) model.lastFullDetailUse = now;
        }
    }

    static boolean takeBake() {
        if (!canBake()) return false;
        long now = Util.getNanos();
        if (frameBakeStart == 0) frameBakeStart = now;
        bakeBudget--;
        return true;
    }

    //For work nobody is looking at: only what trains on screen leave over
    static boolean takeSpareBake() {
        return !waiting && takeBake();
    }

    //Whether takeBake would succeed, before asking costlier questions
    private static boolean canBake() {
        boolean can = bakeBudget >= 1 && (frameBakeStart == 0 || Util.getNanos() - frameBakeStart <= FRAME_BAKE_NANOS);
        if (!can) waiting = true;
        return can;
    }

    //Frees what wasn't drawn for a while (see Model)
    private static void sweep(long now) {
        long keep = DistantTrainsConfig.client().keepMinutes.get() * 60_000L;
        var iterator = models.values().iterator();
        while (iterator.hasNext()) {
            Model model = iterator.next();
            if (model == NONE) continue;
            if (now - model.lastUse > keep * MODEL_KEEP_FACTOR) {
                model.close();
                iterator.remove();
            } else if (now - model.lastFullDetailUse > keep) {
                model.releaseFullDetail();
            }
        }
        //Read for a carriage that wasn't asked for again: read again if it is
        loading.values().removeIf(CompletableFuture::isDone);
    }

    //A carriage's stored data: what is still on its way to the disk, else read from it in the background
    private static CompletableFuture<CompoundTag> stored(Key key) {
        CompoundTag tag = pending.containsKey(key) ? pending.get(key) : writing.get(key);
        return tag != null ? CompletableFuture.completedFuture(tag) : CompletableFuture.supplyAsync(() -> read(key), Util.ioPool());
    }

    //The carriage's model, null while unknown (never seen, still loading from disk, or waiting to be baked)
    static Model model(UUID train, int index) {
        Key key = new Key(train, index);
        Model model = models.get(key);
        if (model == null) {
            CompoundTag tag = pending.get(key);
            if (tag == null) {
                Long reread = rereadAt.get(key);
                if (reread != null && Util.getMillis() < reread) return null;
                var future = loading.computeIfAbsent(key, CarriageCache::stored);
                if (!future.isDone()) return null;
                loading.remove(key);
                tag = future.join();
                if (tag == UNREADABLE) {
                    rereadAt.put(key, Util.getMillis() + RETRY);
                    return null;
                }
                if (tag == null) {
                    models.put(key, NONE);
                    return null;
                }
            }
            //Its lower detail levels need the skins' faces. Asked before taking from the budget: waiting costs nothing
            if (!canBake() || !Aw.ready(tag) || !takeBake()) {
                pending.put(key, tag);
                return null;
            }
            pending.remove(key);
            model = prepare(key, tag);
            if (model != NONE) model.missingSkins.addAll(Aw.missing(tag));
            models.put(key, model);
        }
        if (model == NONE) return null;
        model.lastUse = Util.getMillis();
        return model;
    }

    //Stores a loaded carriage, once per session. forward: the carriage's leading direction in the world, from the
    // train map anchors, so the model ends up the same way round as the anchors it is drawn on.
    static void capture(CarriageContraptionEntity entity, Vec3 forward) {
        if (!DistantTrainsConfig.client().capture.get()) return;
        Key key = new Key(entity.trainId, entity.carriageIndex);
        //A freshly loaded carriage isn't aligned to its track yet, its rotation can still face any way
        if (entity.tickCount < SETTLE_TICKS || captured.contains(key)
                || !(entity.getContraption() instanceof CarriageContraption contraption)) return;
        var blocks = contraption.getBlocks();
        if (blocks.isEmpty()) return;

        //The carriage is built along its assembly direction, find which way round that faces in the world
        Direction along = contraption.getAssemblyDirection();
        Vec3 bogey = Vec3.atBottomCenterOf(BlockPos.ZERO);
        Vec3 alongWorld = entity.toGlobalVector(bogey.add(Vec3.atLowerCornerOf(along.getNormal())), 1)
                .subtract(entity.toGlobalVector(bogey, 1));
        double agreement = alongWorld.normalize().dot(forward.normalize());
        //Neither clearly the same nor the opposite way (sharp curve, stale train map data): ask again next frame
        if (Math.abs(agreement) < MIN_AGREEMENT) return;
        if (agreement < 0) along = along.getOpposite();
        captured.add(key);

        CompoundTag tag = new CompoundTag();
        tag.putInt("format", FORMAT);
        tag.putInt("forward", along.get3DDataValue());
        Map<BlockState, Integer> palette = new HashMap<>();
        ListTag paletteTag = new ListTag();
        long[] positions = new long[blocks.size()];
        int[] states = new int[blocks.size()];
        int i = 0;
        for (var block : blocks.entrySet()) {
            positions[i] = block.getKey().asLong();
            states[i++] = palette.computeIfAbsent(block.getValue().state(), state -> {
                paletteTag.add(NbtUtils.writeBlockState(state));
                return paletteTag.size() - 1;
            });
        }
        tag.put("palette", paletteTag);
        tag.putLongArray("blocks", positions);
        tag.putIntArray("states", states);
        //Block entity data: copycats and Framed Blocks keep the block they imitate in there, their models read it
        ListTag entities = new ListTag();
        var clientTrain = CreateClient.RAILWAYS.trains.get(entity.trainId);
        Carriage carriage = clientTrain != null && entity.carriageIndex < clientTrain.carriages.size()
                ? clientTrain.carriages.get(entity.carriageIndex) : null;
        for (var block : blocks.entrySet()) {
            CompoundTag data = blockEntityData(contraption, block.getKey(), block.getValue().nbt());
            //On a train Create draws bogeys from the train's own bogey data (style, size, upside down), not from
            // their block entity, which can be missing or stale. Their renderers read it from "BogeyData".
            if (carriage != null && block.getValue().state().getBlock() instanceof AbstractBogeyBlock<?>) {
                //The first bogey is the contraption's anchor (0, 0, 0) and the carriage's leading bogey
                CarriageBogey carriageBogey = block.getKey().equals(BlockPos.ZERO) ? carriage.leadingBogey() : carriage.trailingBogey();
                if (carriageBogey != null && carriageBogey.bogeyData != null) {
                    if (data == null) data = new CompoundTag();
                    data.put(AbstractBogeyBlockEntity.BOGEY_DATA_KEY, carriageBogey.bogeyData.copy());
                }
            }
            if (data == null) continue;
            CompoundTag entry = new CompoundTag();
            entry.putLong("pos", block.getKey().asLong());
            entry.put("data", data);
            entities.add(entry);
        }
        tag.put("entities", entities);
        replace(key, tag);
    }

    //Whether a carriage is stored on disk (in any format: /distanttrains bake force replaces old ones too)
    static boolean stored(UUID train, int index) {
        Key key = new Key(train, index);
        return pending.containsKey(key) || file(key).isFile();
    }

    //A carriage sent by the server (/distanttrains bake), in the same format capture stores
    static void store(UUID train, int index, CompoundTag tag) {
        if (tag.getInt("format") != FORMAT) return;
        replace(new Key(train, index), tag);
    }

    //Rebaked from fresh data, replacing what was in memory and on disk
    private static void replace(Key key, CompoundTag tag) {
        Model old = models.remove(key);
        if (old != null) old.close();
        loading.remove(key);
        rereadAt.remove(key);
        pending.put(key, tag);
        writing.put(key, tag);
        Util.ioPool().execute(() -> {
            //Not written: kept in memory instead, for this session
            if (!write(key, tag)) return;
            //Unless a newer one is on its way already
            RenderSystem.recordRenderCall(() -> writing.remove(key, tag));
        });
    }

    //Disk format data (with id) of the client's block entity at pos, what the server sent if there is none. Create
    // keeps them in its client contraption, which it only builds once the carriage is rendered, so ask for it.
    private static CompoundTag blockEntityData(CarriageContraption contraption, BlockPos pos, CompoundTag sent) {
        try {
            BlockEntity blockEntity = contraption.getOrCreateClientContraptionLazy().getBlockEntity(pos);
            if (blockEntity != null) return blockEntity.saveWithFullMetadata();
        } catch (RuntimeException e) {
            warnOnce("Couldn't save the block entity of", contraption.getBlocks().get(pos).state().getBlock(), e);
        }
        return sent;
    }

    //A detached copy of a stored block entity, only there for its model data. update: data is the block entity's
    // update tag (what the server syncs to clients, sent by /distanttrains bake), read through the client update path.
    private static BlockEntity restore(BlockPos pos, BlockState state, CompoundTag data, boolean update) {
        BlockEntity blockEntity = null;
        try {
            if (update && state.getBlock() instanceof EntityBlock entityBlock) {
                blockEntity = entityBlock.newBlockEntity(pos, state);
                if (blockEntity != null) {
                    blockEntity.handleUpdateTag(data);
                    blockEntity.setLevel(Minecraft.getInstance().level);
                }
                return blockEntity;
            }
            //Create's own block entities (copycats, Copycats+, other addons) check a copycat's material against
            // its consumed item when reading the disk format, and drop it if they don't match (placed by command,
            // schematic, another mod). Their client update path reads the same keys without that check. Other mods
            // must use the disk path: Framed Blocks' update path expects its network format.
            if (state.getBlock() instanceof EntityBlock entityBlock) {
                blockEntity = entityBlock.newBlockEntity(pos, state);
                if (blockEntity instanceof SyncedBlockEntity) blockEntity.handleUpdateTag(data);
                else blockEntity = null;
            }
            if (blockEntity == null) blockEntity = BlockEntity.loadStatic(pos, state, data);
            //Some model data getters return nothing without a level
            if (blockEntity != null) blockEntity.setLevel(Minecraft.getInstance().level);
        } catch (RuntimeException e) {
            warnOnce("Couldn't restore the block entity of", state.getBlock(), e);
            return null;
        }
        return blockEntity;
    }

    //Each problem once per block (or render type) and session, with its stack trace, so a block missing from carriage
    // models can be traced in latest.log without flooding it
    private static final Set<String> warned = ConcurrentHashMap.newKeySet();

    private static void warnOnce(String problem, Object subject, Throwable e) {
        if (warned.add(problem + subject)) LOGGER.warn("{} {} in a carriage model, it will be missing there", problem, subject, e);
    }

    //Trains that existed while in this world (every client knows every train), see cleanUp. Main thread only.
    private static final Set<UUID> trainsSeen = new HashSet<>();

    static void trainSeen(UUID train) {
        trainsSeen.add(train);
    }

    //On leaving a world
    static void clear() {
        //Also the trains Create still knows, in case none were drawn (rendering turned off)
        trainsSeen.addAll(CreateClient.RAILWAYS.trains.keySet());
        Set<UUID> seen = Set.copyOf(trainsSeen);
        trainsSeen.clear();
        int days = DistantTrainsConfig.client().keepDays.get();
        Util.ioPool().execute(() -> cleanUp(seen, days));
        //GPU buffers can only be freed on the render thread
        var toClose = new ArrayList<>(models.values());
        RenderSystem.recordRenderCall(() -> toClose.forEach(Model::close));
        models.clear();
        loading.clear();
        pending.clear();
        writing.clear();
        captured.clear();
        rereadAt.clear();
        spriteColours.clear();
        Aw.clear();
    }

    private static File directory() {
        return new File(Minecraft.getInstance().gameDirectory, "distanttrains/carriages");
    }

    private static File file(Key key) {
        return new File(directory(), key.train() + "-" + key.index() + ".nbt");
    }

    //The files' modification time is when their train last existed in a world you were in: files of the trains seen
    // there are touched, files of trains not seen anywhere for days are deleted (taken apart, or on a server you
    // don't play on any more; seen again up close or baked, they come back). Leftover temporary files go too.
    private static void cleanUp(Set<UUID> seen, int days) {
        File[] files = directory().listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis(), day = 24 * 60 * 60 * 1000L;
        int deleted = 0;
        for (File file : files) {
            String name = file.getName();
            if (name.endsWith(".tmp")) {
                if (file.lastModified() < now - day && file.delete()) deleted++;
                continue;
            }
            if (!name.endsWith(".nbt") || name.length() < 36) continue;
            UUID train;
            try {
                train = UUID.fromString(name.substring(0, 36));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (seen.contains(train)) {
                if (!file.setLastModified(now)) LOGGER.warn("Couldn't mark cached carriage {} as in use", file);
            } else if (days > 0 && file.lastModified() < now - days * day && file.delete()) {
                deleted++;
            }
        }
        if (deleted > 0) LOGGER.info("Deleted {} cached carriages of trains not seen for {} days", deleted, days);
    }

    //Null if there is no file
    private static CompoundTag read(Key key) {
        File file = file(key);
        if (!file.isFile()) return null;
        try {
            return NbtIo.readCompressed(file);
        } catch (IOException | RuntimeException e) {
            if (warned.add(file.getName())) LOGGER.warn("Couldn't read cached carriage {}: {}", file, e.toString());
            return UNREADABLE;
        }
    }

    private static boolean write(Key key, CompoundTag tag) {
        File file = file(key);
        try {
            file.getParentFile().mkdirs();
            //Through a temporary file, so a crash mid-write can't leave a broken cache file behind
            File temporary = new File(file.getPath() + ".tmp");
            NbtIo.writeCompressed(tag, temporary);
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            LOGGER.warn("Couldn't store carriage {}: {}", file, e.toString());
            return false;
        }
    }

    //A stored carriage ready to draw: its blocks and block entities restored, the analysis for the lower levels
    // started. Full detail is baked later, only if needed (Model.fullDetail).
    //A stored carriage's blocks, ready to bake: as a level, with the middle of its bogeys and its leading direction
    record Parsed(CarriageLevel level, Vec3 origin, Direction forward) {}

    private static Model prepare(Key key, CompoundTag tag) {
        Parsed parsed = parse(tag);
        if (parsed == null) return NONE;
        var level = parsed.level();
        var parts = shellParts(level.blocks(), level.entities(), level, lit(level), parsed.origin(), parsed.forward());
        var analysis = CompletableFuture.supplyAsync(() -> CarriageShell.build(parts), analysisThread)
                .exceptionally(e -> {
                    warnOnce("Couldn't work out the lower detail levels of", "a carriage", e);
                    return null;
                });
        return new Model(key, parsed.origin(), parsed.forward(), analysis);
    }

    //null for data of another format or without blocks, or none
    static Parsed parse(CompoundTag tag) {
        if (tag == null || tag.getInt("format") != FORMAT) return null;
        var blockLookup = BuiltInRegistries.BLOCK.asLookup();
        ListTag paletteTag = tag.getList("palette", Tag.TAG_COMPOUND);
        BlockState[] palette = new BlockState[paletteTag.size()];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = NbtUtils.readBlockState(blockLookup, paletteTag.getCompound(i));
        }
        long[] positions = tag.getLongArray("blocks");
        int[] states = tag.getIntArray("states");
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        for (int i = 0; i < Math.min(positions.length, states.length); i++) {
            if (states[i] >= 0 && states[i] < palette.length) blocks.put(BlockPos.of(positions[i]), palette[states[i]]);
        }

        Map<BlockPos, BlockEntity> entities = new HashMap<>();
        ListTag entitiesTag = tag.getList("entities", Tag.TAG_COMPOUND);
        for (int i = 0; i < entitiesTag.size(); i++) {
            BlockPos pos = BlockPos.of(entitiesTag.getCompound(i).getLong("pos"));
            BlockState state = blocks.get(pos);
            BlockEntity blockEntity = state == null ? null : restore(pos, state, entitiesTag.getCompound(i).getCompound("data"),
                    entitiesTag.getCompound(i).getBoolean("update"));
            if (blockEntity != null) entities.put(pos, blockEntity);
        }

        if (blocks.isEmpty()) return null;
        return new Parsed(new CarriageLevel(blocks, entities), bogeyCentre(blocks), Direction.from3DDataValue(tag.getInt("forward")));
    }

    //Full detail being made: the block models' vertices per render type (tesselation thread), then on the render
    // thread the block entity renderers added and everything uploaded
    private record Tesselation(CarriageLevel level, BlockAndTintGetter lit, CompletableFuture<Map<RenderType, ByteBuffer>> blocks) {
        //Null if tesselating failed
        private Map<RenderType, VertexBuffer> upload() {
            Map<RenderType, ByteBuffer> vertices = blocks.getNow(null);
            if (vertices == null) return null;
            Map<RenderType, VertexBuffer> buffers = new LinkedHashMap<>();
            Set<RenderType> used = new LinkedHashSet<>();
            MultiBufferSource recorder = recorder(builders, used);
            vertices.forEach((layer, data) -> ((BufferBuilder) recorder.getBuffer(layer)).putBulkData(data));
            recordBlockEntities(level, lit, recorder);
            finish(builders, used, (layer, rendered) -> {
                VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
                buffer.bind();
                buffer.upload(rendered);
                buffers.put(layer, buffer);
            });
            VertexBuffer.unbind();
            return buffers;
        }
    }

    //Starts tesselating a carriage's block models in the background. Model data from block entities is taken here,
    // on the render thread, like the game collects it for its chunk builders.
    private static Tesselation tesselate(CarriageLevel level) {
        Map<BlockPos, ModelData> data = modelData(level);
        BlockAndTintGetter lit = lit(level);
        var blocks = CompletableFuture.supplyAsync(() -> {
            Map<RenderType, ByteBuffer> vertices = new LinkedHashMap<>();
            Set<RenderType> used = new LinkedHashSet<>();
            try {
                recordBlocks(level, lit, data, recorder(tesselationBuilders, used));
                //Copied out, so the builders are free for the next carriage while this one waits for its upload
                finish(tesselationBuilders, used, (layer, rendered) -> {
                    ByteBuffer source = rendered.vertexBuffer();
                    ByteBuffer copy = ByteBuffer.allocate(source.remaining()).put(source).flip();
                    rendered.release();
                    vertices.put(layer, copy);
                });
            } finally {
                //Whatever went wrong, the next carriage gets clean builders
                for (RenderType layer : used) {
                    if (tesselationBuilders.get(layer).building()) tesselationBuilders.get(layer).discard();
                }
            }
            return vertices;
        }, tesselationThread).exceptionally(e -> {
            warnOnce("Couldn't tesselate", "a carriage", e);
            return null;
        });
        return new Tesselation(level, lit, blocks);
    }

    //Tesselates the carriage like a chunk (block models) plus a still picture of its block entity renderers, and hands
    // each render type's vertices to output, which must upload or release them. Render thread.
    static void record(CarriageLevel level, BiConsumer<RenderType, BufferBuilder.RenderedBuffer> output) {
        Set<RenderType> used = new LinkedHashSet<>();
        MultiBufferSource recorder = recorder(builders, used);
        //Unlit: only the BlueMap export records this way, its models aren't lit by the game
        recordBlocks(level, level, modelData(level), recorder);
        recordBlockEntities(level, level, recorder);
        finish(builders, used, output);
    }

    private static BlockAndTintGetter lit(CarriageLevel level) {
        try {
            return CarriageLighting.provider.apply(level, level.blocks().keySet());
        } catch (RuntimeException | LinkageError e) {
            warnOnce("Couldn't light", "a carriage", e);
            return level;
        }
    }

    //Sky light in full, block light as the carriage is lit there (none unless a lighting mod provides it)
    private static int light(BlockAndTintGetter lit, BlockPos pos) {
        return LightTexture.pack(lit.getBrightness(LightLayer.BLOCK, pos), 15);
    }

    //The block light a block shows to the outside (lamps, lit windows), 0 without a lighting mod
    @SuppressWarnings("unchecked")
    private static int glow(BlockAndTintGetter lit, BlockPos pos) {
        return lit instanceof ToIntFunction<?> glow ? ((ToIntFunction<BlockPos>) glow).applyAsInt(pos) : 0;
    }

    //Everything drawn goes into one builder per render type, in the order the types are first used
    private static MultiBufferSource recorder(Map<RenderType, BufferBuilder> builders, Set<RenderType> used) {
        return layer -> {
            BufferBuilder builder = builders.computeIfAbsent(layer, l -> new BufferBuilder(l.bufferSize()));
            if (used.add(layer)) builder.begin(layer.mode(), layer.format());
            return builder;
        };
    }

    //The block entities' model data, render thread
    private static Map<BlockPos, ModelData> modelData(CarriageLevel level) {
        Map<BlockPos, ModelData> data = new HashMap<>();
        for (var entity : level.entities().entrySet()) {
            try {
                data.put(entity.getKey(), entity.getValue().getModelData());
            } catch (RuntimeException e) {
                warnOnce("Couldn't get the model data of", entity.getValue().getBlockState().getBlock(), e);
            }
        }
        return data;
    }

    //Block models, like a chunk. Any thread, as the game's chunk builders.
    private static void recordBlocks(CarriageLevel level, BlockAndTintGetter lit, Map<BlockPos, ModelData> entityData,
                                     MultiBufferSource recorder) {
        var dispatcher = Minecraft.getInstance().getBlockRenderer();
        var random = RandomSource.create();
        var pose = new PoseStack();
        for (var block : level.blocks().entrySet()) {
            BlockPos pos = block.getKey();
            BlockState state = block.getValue();
            //Drawn by their block entity renderer, recorded below
            if (state.getRenderShape() != RenderShape.MODEL) continue;
            var model = dispatcher.getBlockModel(state);
            try {
                //Like a chunk: the block entity's model data, then the model's own additions
                ModelData data = model.getModelData(level, pos, state, entityData.getOrDefault(pos, ModelData.EMPTY));
                random.setSeed(state.getSeed(pos));
                for (RenderType layer : model.getRenderTypes(state, random, data)) {
                    pose.pushPose();
                    pose.translate(pos.getX(), pos.getY(), pos.getZ());
                    try {
                        dispatcher.renderBatched(state, pos, lit, pose, recorder.getBuffer(layer), true, random, data, layer);
                    } finally {
                        pose.popPose();
                    }
                }
            } catch (RuntimeException e) {
                warnOnce("Couldn't bake the model of", state.getBlock(), e);
            }
        }
    }

    //Blocks drawn by a block entity renderer instead of a model (bogeys, Create's sliding doors, many modded doors):
    // their renderer draws once into the recorder, a still picture of them. Render thread.
    private static void recordBlockEntities(CarriageLevel level, BlockAndTintGetter lit, MultiBufferSource recorder) {
        var pose = new PoseStack();
        var blockEntityRenderers = Minecraft.getInstance().getBlockEntityRenderDispatcher();
        for (var entity : level.entities().entrySet()) {
            BlockEntity blockEntity = entity.getValue();
            var renderer = blockEntityRenderers.getRenderer(blockEntity);
            BlockPos pos = entity.getKey();
            if (Aw.LOADED) recordSkin(blockEntity, pos, light(lit, pos), recorder);
            if (renderer == null || unrecordable(blockEntity)) continue;
            pose.pushPose();
            pose.translate(pos.getX(), pos.getY(), pos.getZ());
            try {
                renderer.render(blockEntity, 0, pose, recorder, light(lit, pos), OverlayTexture.NO_OVERLAY);
            } catch (RuntimeException e) {
                warnOnce("Couldn't bake the block entity renderer of", blockEntity.getBlockState().getBlock(), e);
            }
            pose.popPose();
        }
    }

    //Skins in the game's entity layers with AW's textures
    private static void recordSkin(BlockEntity blockEntity, BlockPos pos, int ambient, MultiBufferSource recorder) {
        Aw.faces(blockEntity, pos, face -> {
            RenderType layer = face.translucent() ? RenderType.entityTranslucent(face.texture())
                    : RenderType.entityCutoutNoCull(face.texture());
            var buffer = recorder.getBuffer(layer);
            float[] v = face.vertices();
            int corners = v.length / Aw.Face.STRIDE;
            int light = face.emissive() ? LightTexture.FULL_BRIGHT : ambient;
            //The layers draw quads, a triangle repeats its last corner
            for (int corner = 0; corner < 4; corner++) {
                int i = Math.min(corner, corners - 1) * Aw.Face.STRIDE;
                buffer.vertex(v[i], v[i + 1], v[i + 2], v[i + 8] / 255, v[i + 9] / 255, v[i + 10] / 255, v[i + 11] / 255,
                        v[i + 3], v[i + 4], OverlayTexture.NO_OVERLAY, light, v[i + 5], v[i + 6], v[i + 7]);
            }
        });
    }

    //A skin's faces for the lower detail levels: sampled about every voxel of the shell, each sample a tiny box in
    // carriage frame coordinates in the colour there
    private static void skinParts(BlockEntity blockEntity, BlockPos pos, int glow, Vec3 origin, int fx, int fz,
                                  List<CarriageShell.Part> parts) {
        Aw.faces(blockEntity, pos, face -> {
            float[] v = face.vertices();
            //A triangle is a quad whose last two corners are one
            int b = Aw.Face.STRIDE, c = 2 * b, d = v.length == 3 * b ? c : 3 * b;
            int along = samples(v, 0, b, d, c), across = samples(v, 0, d, b, c);
            for (int i = 0; i < along; i++) {
                for (int j = 0; j < across; j++) {
                    float s = (i + 0.5f) / along, t = (j + 0.5f) / across;
                    float[] at = new float[5];
                    for (int k = 0; k < 5; k++) {
                        at[k] = Mth.lerp(t, Mth.lerp(s, v[k], v[b + k]), Mth.lerp(s, v[d + k], v[c + k]));
                    }
                    int rgb = Aw.colour(face, at[3], at[4]);
                    if (rgb < 0) continue;
                    double x = at[0] - origin.x, z = at[2] - origin.z;
                    float a = (float) (fx * x + fz * z), o = (float) (-fz * x + fx * z), up = (float) (at[1] - origin.y);
                    float r = 0.01f;
                    parts.add(new CarriageShell.Part(new float[] {a - r, a + r, o - r, o + r, up - r, up + r}, rgb,
                            face.emissive() ? 15 : glow));
                }
            }
        });
    }

    //Samples for an edge and the one opposite, one per shell voxel
    private static int samples(float[] v, int from, int to, int otherFrom, int otherTo) {
        double longest = 0;
        for (int[] edge : new int[][] {{from, to}, {otherFrom, otherTo}}) {
            double x = v[edge[1]] - v[edge[0]], y = v[edge[1] + 1] - v[edge[0] + 1], z = v[edge[1] + 2] - v[edge[0] + 2];
            longest = Math.max(longest, Math.sqrt(x * x + y * y + z * z));
        }
        return Mth.clamp((int) Math.ceil(longest * CarriageShell.RES - 0.01), 1, 64);
    }

    //Ends the used builders and hands their vertices to output
    private static void finish(Map<RenderType, BufferBuilder> builders, Set<RenderType> used,
                               BiConsumer<RenderType, BufferBuilder.RenderedBuffer> output) {
        for (RenderType layer : used) {
            BufferBuilder builder = builders.get(layer);
            BufferBuilder.RenderedBuffer rendered;
            try {
                rendered = builder.endOrDiscardIfEmpty();
            } catch (RuntimeException e) {
                //A renderer that failed halfway left an unfinished vertex behind, drop that render type
                warnOnce("Dropped an unfinished render type of carriage models:", layer, e);
                if (builder.building()) builder.discard();
                continue;
            }
            if (rendered != null) output.accept(layer, rendered);
        }
    }

    //What makes up a carriage's outside for its lower detail levels: each block's real shape (copycat panels and
    // Framed Blocks keep theirs) in carriage frame coordinates, with one colour. Left out: bogeys, seats and anything
    // only a block entity renderer draws, except doors, which count as closed so they become flat plates.
    private static List<CarriageShell.Part> shellParts(Map<BlockPos, BlockState> blocks, Map<BlockPos, BlockEntity> entities,
                                                     CarriageLevel level, BlockAndTintGetter lit, Vec3 origin,
                                                     Direction forward) {
        var dispatcher = Minecraft.getInstance().getBlockRenderer();
        int fx = forward.getStepX(), fz = forward.getStepZ();
        List<CarriageShell.Part> parts = new ArrayList<>();
        //Added last: where they share a voxel with a block, the skin shows
        List<CarriageShell.Part> skinParts = new ArrayList<>();
        for (var block : blocks.entrySet()) {
            BlockPos pos = block.getKey();
            BlockState state = block.getValue();
            Block type = state.getBlock();
            if (type instanceof AbstractBogeyBlock<?> || type instanceof SeatBlock) continue;
            if (Aw.LOADED && entities.get(pos) != null) skinParts(entities.get(pos), pos, glow(lit, pos), origin, fx, fz, skinParts);
            boolean door = type instanceof DoorBlock;
            if (!door && state.getRenderShape() != RenderShape.MODEL) continue;
            BlockState shapeState = door && state.hasProperty(DoorBlock.OPEN) ? state.setValue(DoorBlock.OPEN, false) : state;
            List<AABB> shape;
            try {
                shape = shapeState.getShape(level, pos).toAabbs();
            } catch (RuntimeException e) {
                warnOnce("Couldn't get the shape of", type, e);
                continue;
            }
            if (shape.isEmpty()) continue;

            float[] boxes = new float[shape.size() * 6];
            for (int i = 0; i < shape.size(); i++) {
                AABB box = shape.get(i);
                double x0 = pos.getX() + box.minX - origin.x, x1 = pos.getX() + box.maxX - origin.x;
                double z0 = pos.getZ() + box.minZ - origin.z, z1 = pos.getZ() + box.maxZ - origin.z;
                //along = forward . p, across = (forward x up) . p = -fz * x + fx * z; ranges stay ranges, the
                // forward direction is a horizontal axis
                double along0 = fx * x0 + fz * z0, along1 = fx * x1 + fz * z1;
                double across0 = -fz * x0 + fx * z0, across1 = -fz * x1 + fx * z1;
                boxes[i * 6] = (float) Math.min(along0, along1);
                boxes[i * 6 + 1] = (float) Math.max(along0, along1);
                boxes[i * 6 + 2] = (float) Math.min(across0, across1);
                boxes[i * 6 + 3] = (float) Math.max(across0, across1);
                boxes[i * 6 + 4] = (float) (pos.getY() + box.minY - origin.y);
                boxes[i * 6 + 5] = (float) (pos.getY() + box.maxY - origin.y);
            }

            //The colour it shows: its particle texture, which copycat and Framed Blocks models take from the block
            // they imitate, tinted like the block (grass, leaves)
            var model = dispatcher.getBlockModel(state);
            ModelData data = ModelData.EMPTY;
            BlockEntity blockEntity = entities.get(pos);
            try {
                if (blockEntity != null) data = blockEntity.getModelData();
                data = model.getModelData(level, pos, state, data);
                //Invisible in game (no model geometry, nothing a renderer here draws for it): Armourer's Workshop
                // blocks use these as hitboxes for floating text and logos. Their shape would show as solid blocks.
                if (!door && !hasGeometry(model, state, data)) continue;
                int rgb = spriteColour(model.getParticleIcon(data));
                int tint = Minecraft.getInstance().getBlockColors().getColor(state, level, pos, 0);
                if (tint != -1) rgb = multiply(rgb, tint);
                parts.add(new CarriageShell.Part(boxes, rgb, glow(lit, pos)));
            } catch (RuntimeException e) {
                warnOnce("Couldn't get the colour of", type, e);
            }
        }
        parts.addAll(skinParts);
        return parts;
    }

    //Whether a block's model has any faces at all; builtin/entity models (drawn by a block entity renderer) have none
    private static boolean hasGeometry(BakedModel model, BlockState state, ModelData data) {
        RandomSource random = RandomSource.create(42);
        for (RenderType layer : model.getRenderTypes(state, random, data)) {
            if (!model.getQuads(state, null, random, data, layer).isEmpty()) return true;
            for (Direction side : Direction.values()) {
                if (!model.getQuads(state, side, random, data, layer).isEmpty()) return true;
            }
        }
        return false;
    }

    //Block entities whose renderer can't be recorded. Armourer's Workshop hands its skins to its own pipeline, which
    // only puts a marker into the buffers it is given and draws the skin itself later, wherever the render type is
    // next set up: there is nothing to record, and it would draw that skin out of place.
    private static boolean unrecordable(BlockEntity blockEntity) {
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType());
        return type != null && type.getNamespace().equals("armourers_workshop");
    }

    private static final Map<TextureAtlasSprite, Integer> spriteColours = new HashMap<>();

    //Average colour of a texture's visible pixels, darkened towards a window colour as far as it's see-through
    private static int spriteColour(TextureAtlasSprite sprite) {
        return spriteColours.computeIfAbsent(sprite, s -> {
            var contents = s.contents();
            var image = contents.getOriginalImage();
            long r = 0, g = 0, b = 0, alpha = 0;
            for (int y = 0; y < contents.height(); y++) {
                for (int x = 0; x < contents.width(); x++) {
                    int pixel = image.getPixelRGBA(x, y);
                    int a = pixel >>> 24;
                    //ABGR
                    r += (long) (pixel & 255) * a;
                    g += (long) ((pixel >> 8) & 255) * a;
                    b += (long) ((pixel >> 16) & 255) * a;
                    alpha += a;
                }
            }
            if (alpha == 0) return WINDOW;
            int rgb = (int) (r / alpha) << 16 | (int) (g / alpha) << 8 | (int) (b / alpha);
            float coverage = alpha / (255f * contents.width() * contents.height());
            return mix(WINDOW, rgb, coverage);
        });
    }

    private static int mix(int from, int to, float amount) {
        int rgb = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            rgb |= Math.round(Mth.lerp(amount, (from >> shift) & 255, (to >> shift) & 255)) << shift;
        }
        return rgb;
    }

    private static int multiply(int rgb, int tint) {
        int result = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            result |= (((rgb >> shift) & 255) * ((tint >> shift) & 255) / 255) << shift;
        }
        return result;
    }

    //Middle of the carriage's bogeys (bottom centres of their blocks), where the train map's anchors are centred too.
    // From the blocks: the client never learns the contraption's second bogey position (getSecondBogeyPos is null).
    private static Vec3 bogeyCentre(Map<BlockPos, BlockState> blocks) {
        Vec3 sum = Vec3.ZERO;
        int bogeys = 0;
        for (var block : blocks.entrySet()) {
            if (block.getValue().getBlock() instanceof AbstractBogeyBlock<?>) {
                sum = sum.add(Vec3.atBottomCenterOf(block.getKey()));
                bogeys++;
            }
        }
        //The first bogey is the contraption's anchor (0, 0, 0)
        return bogeys == 0 ? Vec3.atBottomCenterOf(BlockPos.ZERO) : sum.scale(1.0 / bogeys);
    }

    //The carriage's blocks as a tiny world for the block renderer: neighbours for face culling and ambient
    // occlusion, full daylight (no light data out there), tints from the biome around the player.
    record CarriageLevel(Map<BlockPos, BlockState> blocks, Map<BlockPos, BlockEntity> entities) implements BlockAndTintGetter {
        @Override
        public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            //Create's copycat models look up their material here
            return entities.get(pos);
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            return Minecraft.getInstance().level.getShade(direction, shade);
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return Minecraft.getInstance().level.getLightEngine();
        }

        @Override
        public int getBrightness(LightLayer layer, BlockPos pos) {
            return layer == LightLayer.SKY ? 15 : 0;
        }

        @Override
        public int getRawBrightness(BlockPos pos, int darkening) {
            return 15 - darkening;
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            var mc = Minecraft.getInstance();
            return mc.level.getBlockTint(mc.player != null ? mc.player.blockPosition() : BlockPos.ZERO, resolver);
        }

        @Override
        public int getHeight() {
            return 4096;
        }

        @Override
        public int getMinBuildHeight() {
            return -2048;
        }
    }
}
