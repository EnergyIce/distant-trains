package io.github.energyice.distanttrains;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import com.simibubi.create.AllPartialModels;
import com.simibubi.create.CreateClient;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackMaterial;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.createmod.catnip.data.Couple;
import net.createmod.catnip.render.CachedBuffers;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

//Create's train tracks beyond the render distance. Every client knows the whole track graph (Create sends all of it
// on joining and every change after), so they need nothing from the server. Up close they're built per chunk the way
// Create builds curves, from its own track models and segment layout, which also brings in add-on tracks (Steam 'n'
// Rails' gauges, monorails, phantom tracks). Further away flat lines in their colours, built per 128 block region and
// kept on the graphics card, rebuilt only when what they show changes. Like trains, only where the LOD mod has terrain
// and never in chunks the game draws itself.
final class DistantTracks {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int DAYLIGHT = LightTexture.pack(0, 15);
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    //Lines: both rails while they are at least this many pixels apart, otherwise one line while it is this wide
    private static final double RAIL_GAP_PIXELS = 1.5, LINE_PIXELS = 1;
    //Rail lines never get thinner than this on screen, a real rail is a fraction of a pixel long before the lines start
    private static final double RAIL_MIN_PIXELS = 0.75;
    //Line regions are rebuilt once the size of a pixel there changed by this factor
    private static final double LINE_SCALE_STEP = Math.log(1.25);
    //Regions are 8 by 8 chunks
    private static final int REGION_CHUNK_BITS = 3, REGION_BLOCKS = 16 << REGION_CHUNK_BITS;
    //Half the diagonal of a region, and of a chunk, in blocks
    private static final double REGION_RADIUS = REGION_BLOCKS * 0.71, CHUNK_RADIUS = 12;
    //Which of a region's chunks show (not drawn by the game, on LOD terrain) is checked again this often, and whenever
    // the camera moves into another chunk
    private static final long SHOWN_NANOS = 1_000_000_000L;
    //Frame time for building chunk models and line regions, at least one per frame
    private static final long BUILD_NANOS = 2_000_000;
    //Chunk models and line regions not drawn for this long are freed
    private static final long UNUSED_NANOS = 10_000_000_000L;
    //Line samples along curves, in Create's segments (half a block each)
    private static final int LINE_STEP = 4;
    private static final Method phantomVisible = findPhantomVisible();

    //A stretch of track: a whole curve, or the part of a straight edge in one chunk. Kept as the values Create builds a
    // curve from, so equal pieces compare equal after the graph is sent again.
    private record Piece(TrackMaterial material, Vec3 start1, Vec3 start2, Vec3 axis1, Vec3 axis2, Vec3 normal1,
                         Vec3 normal2, boolean girder) {
        //A new one every time: Create keeps the segments it works out in the connection, they'd stay in memory
        BezierConnection connection() {
            return new BezierConnection(Couple.create(BlockPos.containing(start1), BlockPos.containing(start2)),
                    Couple.create(start1, start2), Couple.create(axis1, axis2), Couple.create(normal1, normal2), true,
                    girder, material);
        }
    }

    private static final class Chunk {
        final int x, z;
        final Set<Piece> pieces = new HashSet<>();
        double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        //Create's models, empty if nothing came out, null until built
        Map<RenderType, VertexBuffer> model;
        long drawn;
        //Lines per material: pairs of points along the track, each x, y, z, then across and up (unit vectors), all
        // relative to the chunk's corner. Null until first needed.
        Map<TrackMaterial, float[]> lines;

        //New or changed since the graph was last sorted into chunks
        boolean changed = true;

        Chunk(int x, int z) {
            this.x = x;
            this.z = z;
        }

        void free() {
            if (model != null) model.values().forEach(VertexBuffer::close);
            model = null;
        }
    }

    //8 by 8 chunks: far away a whole network takes few draws
    private static final class Region {
        final int x, z;
        //At most 64, their places are the bits of the masks
        final List<Chunk> chunks = new ArrayList<>();
        //The chunks that show, as of shownAt with the camera in chunk shownFrom
        long shown, shownAt, shownFrom = Long.MIN_VALUE;
        double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        boolean phantom;
        //Lines of the chunks in linesMask, at the pixel size of linesScale, with phantom tracks if linesPhantoms. Null
        // if nothing came out.
        Map<RenderType, VertexBuffer> lines;
        //Never built: no pixel size is this
        long linesMask, linesScale = Long.MIN_VALUE, drawn;
        boolean linesPhantoms;

        Region(int x, int z) {
            this.x = x;
            this.z = z;
        }

        void free() {
            if (lines != null) lines.values().forEach(VertexBuffer::close);
            lines = null;
            linesScale = Long.MIN_VALUE;
        }
    }

    //What a material looks like, measured on a short straight piece of it. Across and up from the track's centre
    // line (Create's node positions), in blocks.
    // Colours as seen from above, with how much of the track's width they cover: ties have gaps between them, and
    // some tracks have see-through ties (Steam 'n' Rails' tieless ones). tie*: the ties alone, line*: ties and rails
    // together, for the single line far away.
    private record Profile(int tieColour, float tieAlpha, int railColour, int lineColour, float lineAlpha,
                           float halfWidth, float tieTop, float[] rails, float railHalfWidth, float railTop,
                           boolean phantom) {}

    private static final Long2ObjectMap<Chunk> chunks = new Long2ObjectOpenHashMap<>();
    private static final Long2ObjectMap<Region> regions = new Long2ObjectOpenHashMap<>();
    //Plain white in the block atlas: lines are drawn with the game's own translucent layer, for its fog and daylight
    private static final ResourceLocation WHITE = new ResourceLocation(DistantTrains.MOD_ID, "block/white");
    private static TextureAtlasSprite white;
    private static final Map<TrackMaterial, Profile> profiles = new HashMap<>();
    //Chunks that were on visible terrain last time that was known (see onTerrain)
    private static final LongOpenHashSet onTerrain = new LongOpenHashSet();
    private static final BufferBuilder builder = new BufferBuilder(1 << 16);
    private static int indexedVersion = -1;
    private static ResourceKey<Level> indexedDimension;

    private DistantTracks() {}

    //Adds this frame's tracks to modelDraws. Returns the distance of the nearest one, infinite for none.
    static double collect(Minecraft mc, Matrix4f pose, Vec3 cam, FrustumIntersection culling, DistantTrainRenderer.Lod lod,
                          DistantTrainRenderer.Fog fog, double pixelSize, List<DistantTrainRenderer.ModelDraw> modelDraws) {
        var config = DistantTrainsConfig.client();
        //Without an LOD mod all terrain there is comes from the game, and so do its tracks
        if (!config.tracks.get() || lod.lodTerrain() == null) return Double.POSITIVE_INFINITY;
        index(mc);
        double fullDetail = config.trackDetail.getF(), hysteresis = config.hysteresis.getF();
        int renderDistance = mc.options.getEffectiveRenderDistance();
        int camX = Mth.floor(cam.x) >> 4, camZ = Mth.floor(cam.z) >> 4;
        long now = System.nanoTime(), deadline = now + BUILD_NANOS;
        //Built while resources reload, they would use the textures' old places
        boolean build = mc.getOverlay() == null;
        boolean built = false;
        double nearest = Double.POSITIVE_INFINITY;
        long camChunk = ChunkPos.asLong(camX, camZ);
        //Beyond this not a single block covers enough pixels for models
        double modelReach = hysteresis / (fullDetail * pixelSize);
        var profiler = mc.getProfiler();
        for (Region region : regions.values()) {
            double ox = (region.x * REGION_BLOCKS) - cam.x, oz = (region.z * REGION_BLOCKS) - cam.z;
            double cx = ox + REGION_BLOCKS / 2.0, cy = (region.minY + region.maxY) / 2 - cam.y, cz = oz + REGION_BLOCKS / 2.0;
            double distance = Math.sqrt(cx * cx + cy * cy + cz * cz);
            double closest = Math.max(1, distance - REGION_RADIUS);
            if (closest > lod.range()) continue;
            //Fully in the fog even at its nearest point
            double toClosest = closest / distance;
            if (fog != null && fog.amount(cx * toClosest, cy * toClosest, cz * toClosest) >= 0.999f) continue;
            //Ties stick out past the track's centre line, curves are a bit higher than their ends
            if (!culling.testAab((float) ox - 2, (float) (region.minY - cam.y) - 2, (float) oz - 2,
                    (float) ox + REGION_BLOCKS + 2, (float) (region.maxY - cam.y) + 2, (float) oz + REGION_BLOCKS + 2)) continue;
            if (region.shownFrom != camChunk || now - region.shownAt > SHOWN_NANOS) {
                region.shown = shown(mc, lod, region, camX, camZ, renderDistance);
                region.shownFrom = camChunk;
                region.shownAt = now;
            }
            long lineMask = region.shown;
            if (lineMask == 0) continue;
            if (closest <= modelReach) {
                profiler.push("models");
                for (int i = 0; i < region.chunks.size(); i++) {
                    if ((lineMask & 1L << i) == 0) continue;
                    Chunk chunk = region.chunks.get(i);
                    double chunkX = (chunk.x << 4) - cam.x, chunkZ = (chunk.z << 4) - cam.z;
                    double chunkY = (chunk.minY + chunk.maxY) / 2 - cam.y;
                    double chunkDistance = Math.sqrt(Mth.lengthSquared(chunkX + 8, chunkY, chunkZ + 8));
                    double perBlock = 1 / (chunkDistance * pixelSize);
                    if (perBlock < (chunk.model != null ? fullDetail / hysteresis : fullDetail * hysteresis)) continue;
                    if (chunk.model == null && build && (!built || System.nanoTime() < deadline)) {
                        chunk.model = buildModel(chunk);
                        built = true;
                    }
                    if (chunk.model == null) continue;
                    chunk.drawn = now;
                    nearest = Math.min(nearest, chunkDistance - CHUNK_RADIUS);
                    //Like trains: LOD terrain is made of blocks about this big, its surface rounded up to them
                    double lift = chunkDistance * pixelSize * lod.blockPixels();
                    if (!chunk.model.isEmpty()) {
                        modelDraws.add(new DistantTrainRenderer.ModelDraw(chunk.model,
                                new Matrix4f(pose).translate((float) chunkX, (float) (lift - cam.y), (float) chunkZ), DAYLIGHT));
                    }
                    lineMask &= ~(1L << i);
                }
                profiler.pop();
                if (lineMask == 0) continue;
            }
            double pixel = distance * pixelSize;
            long scale = Math.round(Math.log(pixel) / LINE_SCALE_STEP);
            boolean phantoms = region.phantom && phantomVisible();
            if ((lineMask != region.linesMask || scale != region.linesScale || phantoms != region.linesPhantoms)
                    && build && (!built || System.nanoTime() < deadline)) {
                profiler.push("buildLines");
                buildLines(region, lineMask, Math.exp(scale * LINE_SCALE_STEP));
                profiler.pop();
                region.linesMask = lineMask;
                region.linesScale = scale;
                region.linesPhantoms = phantoms;
                built = true;
            }
            if (region.lines == null) continue;
            region.drawn = now;
            nearest = Math.min(nearest, closest);
            double lift = pixel * lod.blockPixels();
            modelDraws.add(new DistantTrainRenderer.ModelDraw(region.lines,
                    new Matrix4f(pose).translate((float) ox, (float) (lift - cam.y), (float) oz), DAYLIGHT));
        }
        //Out of sight, out of range or drawn in another way for a while: the memory goes back
        for (Chunk chunk : chunks.values()) {
            if (chunk.model != null && now - chunk.drawn > UNUSED_NANOS) chunk.free();
        }
        for (Region region : regions.values()) {
            if (region.lines != null && now - region.drawn > UNUSED_NANOS) region.free();
        }
        return nearest;
    }

    //A region's chunks that show: the game doesn't draw them itself (with its own tracks), and the LOD mod has terrain
    private static long shown(Minecraft mc, DistantTrainRenderer.Lod lod, Region region, int camX, int camZ, int renderDistance) {
        long shown = 0;
        for (int i = 0; i < region.chunks.size(); i++) {
            Chunk chunk = region.chunks.get(i);
            if (Math.abs(chunk.x - camX) <= renderDistance && Math.abs(chunk.z - camZ) <= renderDistance
                    && mc.level.getChunkSource().hasChunk(chunk.x, chunk.z)) continue;
            if (onTerrain(lod, chunk)) shown |= 1L << i;
        }
        return shown;
    }

    //Whether the LOD mod has terrain at a chunk. While it hasn't answered yet, the chunk stays as it was.
    private static boolean onTerrain(DistantTrainRenderer.Lod lod, Chunk chunk) {
        long key = ChunkPos.asLong(chunk.x, chunk.z);
        Boolean terrain = LodTerrain.at(lod.lodTerrain(), (chunk.x << 4) + 8, (chunk.z << 4) + 8);
        if (terrain == null) return onTerrain.contains(key);
        if (terrain) onTerrain.add(key);
        else onTerrain.remove(key);
        return terrain;
    }

    //Sorts the track graph of this dimension into chunks again whenever Create applied a change to it. Chunks whose
    // pieces stayed the same keep their models.
    private static void index(Minecraft mc) {
        var railways = CreateClient.RAILWAYS;
        var dimension = mc.level.dimension();
        if (railways.version == indexedVersion && dimension.equals(indexedDimension)) return;
        if (!dimension.equals(indexedDimension)) onTerrain.clear();
        indexedVersion = railways.version;
        indexedDimension = dimension;
        Long2ObjectMap<Chunk> fresh = new Long2ObjectOpenHashMap<>();
        for (TrackGraph graph : railways.trackNetworks.values()) {
            for (TrackNodeLocation location : graph.getNodes()) {
                if (!dimension.equals(location.dimension)) continue;
                TrackNode node = graph.locateNode(location);
                if (node == null) continue;
                for (var connection : graph.getConnectionsFrom(node).entrySet()) {
                    TrackEdge edge = connection.getValue();
                    if (edge.isInterDimensional() || edge.getTrackMaterial() == null) continue;
                    //Create keeps every edge twice, once from each end
                    if (edge.isTurn()) {
                        if (edge.getTurn().isPrimary()) addCurve(fresh, edge.getTurn());
                    } else if (node.getNetId() < connection.getKey().getNetId()) {
                        addStraight(fresh, edge);
                    }
                }
            }
        }
        for (var entry : fresh.long2ObjectEntrySet()) {
            Chunk old = chunks.remove(entry.getLongKey());
            if (old == null) continue;
            if (old.pieces.equals(entry.getValue().pieces)) {
                entry.getValue().model = old.model;
                entry.getValue().drawn = old.drawn;
                entry.getValue().lines = old.lines;
                entry.getValue().changed = false;
            } else {
                old.free();
            }
        }
        chunks.values().forEach(Chunk::free);
        chunks.clear();
        chunks.putAll(fresh);
        //Regions keep their lines until rebuilt, those with changed chunks are rebuilt first chance
        Long2ObjectMap<Region> freshRegions = new Long2ObjectOpenHashMap<>();
        for (Chunk chunk : chunks.values()) {
            int x = chunk.x >> REGION_CHUNK_BITS, z = chunk.z >> REGION_CHUNK_BITS;
            Region region = freshRegions.computeIfAbsent(ChunkPos.asLong(x, z), key -> new Region(x, z));
            region.chunks.add(chunk);
            region.minY = Math.min(region.minY, chunk.minY);
            region.maxY = Math.max(region.maxY, chunk.maxY);
            for (Piece piece : chunk.pieces) region.phantom |= phantom(piece.material());
        }
        for (var entry : freshRegions.long2ObjectEntrySet()) {
            Region old = regions.remove(entry.getLongKey());
            if (old == null) continue;
            Region region = entry.getValue();
            region.lines = old.lines;
            region.drawn = old.drawn;
            boolean same = old.chunks.size() == region.chunks.size();
            for (int i = 0; same && i < region.chunks.size(); i++) {
                Chunk now = region.chunks.get(i), before = old.chunks.get(i);
                same = !now.changed && now.x == before.x && now.z == before.z;
            }
            if (same) {
                region.linesMask = old.linesMask;
                region.linesScale = old.linesScale;
                region.linesPhantoms = old.linesPhantoms;
            }
        }
        regions.values().forEach(Region::free);
        regions.clear();
        regions.putAll(freshRegions);
    }

    //Steam 'n' Rails: phantom, phantom_wide, phantom_narrow
    private static boolean phantom(TrackMaterial material) {
        return material.id.getNamespace().equals("railways") && material.id.getPath().startsWith("phantom");
    }

    //A curve goes into every chunk one of its segments is in, which then builds only those
    private static void addCurve(Long2ObjectMap<Chunk> into, BezierConnection turn) {
        var piece = new Piece(turn.getMaterial(), turn.starts.getFirst(), turn.starts.getSecond(), turn.axes.getFirst(),
                turn.axes.getSecond(), turn.normals.getFirst(), turn.normals.getSecond(), turn.hasGirder);
        for (int i = 0; i <= turn.getSegmentCount(); i++) {
            add(into, piece, turn.getPosition(turn.getSegmentT(i)));
        }
    }

    //A straight edge is cut where it crosses into another chunk, on Create's half block segment steps
    private static void addStraight(Long2ObjectMap<Chunk> into, TrackEdge edge) {
        Vec3 from = edge.node1.getLocation().getLocation(), to = edge.node2.getLocation().getLocation();
        double length = from.distanceTo(to);
        if (length < 1e-3) return;
        Vec3 axis = to.subtract(from).scale(1 / length);
        Vec3 normal1 = edge.node1.getNormal(), normal2 = edge.node2.getNormal();
        int steps = Math.max(1, (int) Math.round(length * 2));
        int start = 0;
        long chunk = chunkOf(from.lerp(to, 0.5 / steps));
        for (int k = 1; k <= steps; k++) {
            long next = k == steps ? Long.MIN_VALUE : chunkOf(from.lerp(to, (k + 0.5) / steps));
            if (next == chunk) continue;
            double t1 = (double) start / steps, t2 = (double) k / steps;
            Vec3 start1 = from.lerp(to, t1), start2 = from.lerp(to, t2);
            var piece = new Piece(edge.getTrackMaterial(), start1, start2, axis, axis.reverse(),
                    normal1.lerp(normal2, t1).normalize(), normal1.lerp(normal2, t2).normalize(), false);
            Chunk added = add(into, piece, start1.lerp(start2, 0.5));
            //Its ends for the height range, on slopes they're up to 16 blocks apart
            added.minY = Math.min(added.minY, Math.min(start1.y, start2.y));
            added.maxY = Math.max(added.maxY, Math.max(start1.y, start2.y));
            start = k;
            chunk = next;
        }
    }

    private static long chunkOf(Vec3 position) {
        return ChunkPos.asLong(Mth.floor(position.x) >> 4, Mth.floor(position.z) >> 4);
    }

    private static Chunk add(Long2ObjectMap<Chunk> into, Piece piece, Vec3 position) {
        int x = Mth.floor(position.x) >> 4, z = Mth.floor(position.z) >> 4;
        Chunk chunk = into.computeIfAbsent(ChunkPos.asLong(x, z), key -> new Chunk(x, z));
        chunk.pieces.add(piece);
        chunk.minY = Math.min(chunk.minY, position.y);
        chunk.maxY = Math.max(chunk.maxY, position.y);
        return chunk;
    }

    //Create's track models for the segments in this chunk, laid out like TrackRenderer.renderBezierTurn does for
    // curves, relative to the chunk's corner. Lit by daylight, like the carriages.
    private static Map<RenderType, VertexBuffer> buildModel(Chunk chunk) {
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
        var poses = new PoseStack();
        Piece current = null;
        try {
            for (Piece piece : chunk.pieces) {
                current = piece;
                var holder = piece.material().getModelHolder();
                if (holder == null) continue;
                BezierConnection connection = piece.connection();
                BlockPos origin = connection.bePositions.getFirst();
                poses.pushPose();
                poses.translate(origin.getX() - (chunk.x << 4), origin.getY(), origin.getZ() - (chunk.z << 4));
                var segments = connection.getBakedSegments();
                var girders = connection.hasGirder ? connection.getBakedGirders() : null;
                for (int i = 1; i < segments.length; i++) {
                    BlockPos block = segments.lightPosition[i].offset(origin);
                    if (block.getX() >> 4 != chunk.x || block.getZ() >> 4 != chunk.z) continue;
                    if (girders != null && i < girders.length) {
                        for (boolean first : new boolean[] {true, false}) {
                            render(AllPartialModels.GIRDER_SEGMENT_MIDDLE, girders.beams[i].get(first), poses);
                            render(AllPartialModels.GIRDER_SEGMENT_TOP, girders.beamCaps[i].get(true).get(first), poses);
                            render(AllPartialModels.GIRDER_SEGMENT_BOTTOM, girders.beamCaps[i].get(false).get(first), poses);
                        }
                    }
                    render(holder.tie(), segments.tieTransform[i], poses);
                    render(holder.leftSegment(), segments.railTransforms[i].getFirst(), poses);
                    render(holder.rightSegment(), segments.railTransforms[i].getSecond(), poses);
                }
                poses.popPose();
            }
        } catch (RuntimeException e) {
            //An add-on track Create's layout doesn't work for: this chunk stays without models, the game goes on
            warnOnce(current.material(), e);
            builder.discard();
            return Map.of();
        }
        var rendered = builder.endOrDiscardIfEmpty();
        if (rendered == null) return Map.of();
        var buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
        buffer.bind();
        buffer.upload(rendered);
        VertexBuffer.unbind();
        //The layer Create draws its curves in
        return Map.of(RenderType.cutoutMipped(), buffer);
    }

    private static void render(PartialModel model, PoseStack.Pose transform, PoseStack poses) {
        CachedBuffers.partial(model, AIR).mulPose(transform.pose()).mulNormal(transform.normal()).light(DAYLIGHT)
                .renderInto(poses, builder);
    }

    private static final Set<TrackMaterial> warned = new HashSet<>();

    private static void warnOnce(TrackMaterial material, RuntimeException e) {
        if (warned.add(material)) LOGGER.warn("Couldn't build distant tracks of {}", material.id, e);
    }

    //Flat lines in the track's colours, see-through as far as the ground shows between ties, for the chunks in mask: the
    // ties as one band and both rails on it while they're far enough apart on screen, further away one line for all of
    // it, nothing once that is thinner than a pixel. pixel: blocks per pixel there. Relative to the region's corner.
    private static void buildLines(Region region, long mask, double pixel) {
        if (white == null) white = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS).getSprite(WHITE);
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
        for (int i = 0; i < region.chunks.size(); i++) {
            if ((mask & 1L << i) == 0) continue;
            Chunk chunk = region.chunks.get(i);
            if (chunk.lines == null) chunk.lines = lines(chunk);
            float dx = (chunk.x << 4) - region.x * REGION_BLOCKS, dz = (chunk.z << 4) - region.z * REGION_BLOCKS;
            for (var entry : chunk.lines.entrySet()) {
                Profile profile = profile(entry.getKey());
                if (profile == null || 2 * profile.halfWidth() < LINE_PIXELS * pixel) continue;
                //Invisible unless the player holds what reveals them, just like up close
                if (profile.phantom() && !phantomVisible()) continue;
                float[] rails = profile.rails();
                boolean showRails = rails.length == 2 && Math.abs(rails[0] - rails[1]) >= RAIL_GAP_PIXELS * pixel;
                int bandColour = showRails ? profile.tieColour() : profile.lineColour();
                int bandAlpha = Math.round(255 * (showRails ? profile.tieAlpha() : profile.lineAlpha()));
                float railHalfWidth = (float) Math.max(profile.railHalfWidth(), RAIL_MIN_PIXELS * pixel / 2);
                float[] p = entry.getValue();
                for (int a = 0; a < p.length; a += 18) {
                    if (bandAlpha >= 4) band(p, a, dx, dz, 0, profile.halfWidth(), profile.tieTop(), bandColour, bandAlpha);
                    if (!showRails) continue;
                    for (float across : rails) band(p, a, dx, dz, across, railHalfWidth, profile.railTop(), profile.railColour(), 255);
                }
            }
        }
        var rendered = builder.endOrDiscardIfEmpty();
        if (rendered == null) {
            region.free();
            return;
        }
        VertexBuffer buffer = region.lines != null ? region.lines.get(RenderType.translucent()) : new VertexBuffer(VertexBuffer.Usage.STATIC);
        buffer.bind();
        buffer.upload(rendered);
        VertexBuffer.unbind();
        region.lines = Map.of(RenderType.translucent(), buffer);
    }

    //A quad along a pair of points: across from the centre line, halfWidth to each side, up above it
    private static void band(float[] p, int a, float dx, float dz, float across, float halfWidth, float up, int rgb, int alpha) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        float u = (white.getU0() + white.getU1()) / 2, v = (white.getV0() + white.getV1()) / 2;
        for (int corner = 0; corner < 4; corner++) {
            //Counter-clockwise seen from above, the side the game's layer doesn't cull
            int point = a + (corner == 0 || corner == 3 ? 0 : 9);
            float side = across + (corner < 2 ? -halfWidth : halfWidth);
            float x = p[point] + p[point + 3] * side + p[point + 6] * up;
            float y = p[point + 1] + p[point + 4] * side + p[point + 7] * up;
            float z = p[point + 2] + p[point + 5] * side + p[point + 8] * up;
            builder.vertex(dx + x, y, dz + z).color(r, g, b, alpha).uv(u, v).uv2(DAYLIGHT).normal(0, 1, 0).endVertex();
        }
    }

    //Line point pairs of a chunk's pieces, by material. Curves every few segments, each pair where its middle is in
    // the chunk; straights are cut at the chunk already.
    private static Map<TrackMaterial, float[]> lines(Chunk chunk) {
        Map<TrackMaterial, List<Float>> points = new HashMap<>();
        double ox = chunk.x << 4, oz = chunk.z << 4;
        for (Piece piece : chunk.pieces) {
            var list = points.computeIfAbsent(piece.material(), material -> new ArrayList<>());
            BezierConnection connection = piece.connection();
            int segments = connection.getSegmentCount();
            if (segments == 0) continue;
            double previous = 0;
            for (int i = LINE_STEP; i < segments + LINE_STEP; i += LINE_STEP) {
                double t = connection.getSegmentT(Math.min(i, segments));
                Vec3 middle = connection.getPosition((previous + t) / 2);
                if (Mth.floor(middle.x) >> 4 == chunk.x && Mth.floor(middle.z) >> 4 == chunk.z) {
                    point(list, connection, previous, ox, oz);
                    point(list, connection, t, ox, oz);
                }
                previous = t;
            }
        }
        Map<TrackMaterial, float[]> lines = new HashMap<>();
        points.forEach((material, list) -> {
            float[] array = new float[list.size()];
            for (int i = 0; i < array.length; i++) array[i] = list.get(i);
            lines.put(material, array);
        });
        return lines;
    }

    //Position, across and up at t, the way Create's segments are laid out: across is its face normal x direction
    private static void point(List<Float> into, BezierConnection connection, double t, double ox, double oz) {
        Vec3 position = connection.getPosition(t);
        Vec3 ahead = connection.getPosition(Math.min(1, t + 1e-3)), behind = connection.getPosition(Math.max(0, t - 1e-3));
        Vec3 direction = ahead.subtract(behind).normalize();
        Vec3 up = connection.getNormal(t);
        Vec3 across = up.cross(direction).normalize();
        into.add((float) (position.x - ox));
        into.add((float) position.y);
        into.add((float) (position.z - oz));
        into.add((float) across.x);
        into.add((float) across.y);
        into.add((float) across.z);
        into.add((float) up.x);
        into.add((float) up.y);
        into.add((float) up.z);
    }

    //Measured once per material on a piece 4 blocks long along z, across is then x. Null if it has no models.
    private static Profile profile(TrackMaterial material) {
        return profiles.computeIfAbsent(material, m -> {
            var holder = m.getModelHolder();
            if (holder == null) return null;
            try {
                var up = new Vec3(0, 1, 0);
                var reference = new BezierConnection(Couple.create(BlockPos.ZERO, new BlockPos(0, 0, 4)),
                        Couple.create(Vec3.ZERO, new Vec3(0, 0, 4)), Couple.create(new Vec3(0, 0, 1), new Vec3(0, 0, -1)),
                        Couple.create(up, up), true, false, m);
                var segments = reference.getBakedSegments();
                int i = segments.length / 2;
                Bounds tie = bounds(holder.tie(), segments.tieTransform[i]);
                Bounds left = bounds(holder.leftSegment(), segments.railTransforms[i].getFirst());
                Bounds right = bounds(holder.rightSegment(), segments.railTransforms[i].getSecond());
                float leftMiddle = (left.minX + left.maxX) / 2, rightMiddle = (right.minX + right.maxX) / 2;
                //A monorail has its "rails" above each other
                float[] rails = Math.abs(leftMiddle - rightMiddle) < 0.25f ? new float[] {leftMiddle} : new float[] {leftMiddle, rightMiddle};
                float railHalfWidth = Math.max(left.maxX - left.minX, right.maxX - right.minX) / 2;
                float halfWidth = Math.max(Math.max(-tie.minX, tie.maxX), Math.max(Math.max(-left.minX, left.maxX),
                        Math.max(-right.minX, right.maxX)));
                //What one segment of the track covers seen from above, and the area it takes up
                var ties = new Cover();
                ties.add(holder.tie(), segments.tieTransform[i]);
                var railCover = new Cover();
                railCover.add(holder.leftSegment(), segments.railTransforms[i].getFirst());
                railCover.add(holder.rightSegment(), segments.railTransforms[i].getSecond());
                var all = new Cover();
                all.add(ties);
                all.add(railCover);
                var here = segments.tieTransform[i].pose().getTranslation(new Vector3f());
                var next = segments.tieTransform[i + 1].pose().getTranslation(new Vector3f());
                double area = 2 * halfWidth * here.distance(next);
                return new Profile(ties.colour(), ties.share(area), railCover.colour(), all.colour(), all.share(area),
                        halfWidth, tie.maxY, rails, railHalfWidth, Math.max(left.maxY, right.maxY), phantom(m));
            } catch (RuntimeException e) {
                warnOnce(m, e);
                return null;
            }
        });
    }

    //Extent of a model put where Create puts it
    private static Bounds bounds(PartialModel model, PoseStack.Pose transform) {
        var bounds = new Bounds();
        CachedBuffers.partial(model, AIR).mulPose(transform.pose()).mulNormal(transform.normal()).renderInto(new PoseStack(), bounds);
        return bounds;
    }

    private static final class Bounds implements VertexConsumer {
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;

        @Override
        public VertexConsumer vertex(double x, double y, double z) {
            minX = Math.min(minX, (float) x);
            maxX = Math.max(maxX, (float) x);
            minY = Math.min(minY, (float) y);
            maxY = Math.max(maxY, (float) y);
            return this;
        }

        @Override
        public VertexConsumer color(int r, int g, int b, int a) {
            return this;
        }

        @Override
        public VertexConsumer uv(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer uv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer normal(float x, float y, float z) {
            return this;
        }

        @Override
        public void endVertex() {}

        @Override
        public void defaultColor(int r, int g, int b, int a) {}

        @Override
        public void unsetDefaultColor() {}
    }

    //Area of upward faces seen from above, in square blocks, counting only their textures' opaque pixels, and the
    // colour of those pixels
    private static final class Cover {
        double area, r, g, b;

        void add(Cover other) {
            area += other.area;
            r += other.r;
            g += other.g;
            b += other.b;
        }

        //A model's faces where Create puts it
        void add(PartialModel model, PoseStack.Pose transform) {
            var random = RandomSource.create(42);
            Vector3f[] corners = {new Vector3f(), new Vector3f(), new Vector3f(), new Vector3f()};
            for (Direction side : SIDES) {
                for (BakedQuad quad : model.get().getQuads(null, side, random)) {
                    int[] vertices = quad.getVertices();
                    int stride = vertices.length / 4;
                    float u0 = Float.POSITIVE_INFINITY, u1 = Float.NEGATIVE_INFINITY, v0 = Float.POSITIVE_INFINITY, v1 = Float.NEGATIVE_INFINITY;
                    for (int k = 0; k < 4; k++) {
                        int at = k * stride;
                        transform.pose().transformPosition(Float.intBitsToFloat(vertices[at]),
                                Float.intBitsToFloat(vertices[at + 1]), Float.intBitsToFloat(vertices[at + 2]), corners[k]);
                        float u = Float.intBitsToFloat(vertices[at + 4]), v = Float.intBitsToFloat(vertices[at + 5]);
                        u0 = Math.min(u0, u);
                        u1 = Math.max(u1, u);
                        v0 = Math.min(v0, v);
                        v1 = Math.max(v1, v);
                    }
                    var normal = new Vector3f(corners[1]).sub(corners[0]).cross(new Vector3f(corners[2]).sub(corners[0]));
                    if (normal.lengthSquared() < 1e-12f || normal.normalize().y < 0.5f) continue;
                    //Shoelace, on the ground
                    double shoelace = 0;
                    for (int k = 0; k < 4; k++) {
                        Vector3f a = corners[k], c = corners[(k + 1) % 4];
                        shoelace += (double) a.x * c.z - (double) c.x * a.z;
                    }
                    double[] look = sample(quad.getSprite(), u0, u1, v0, v1);
                    double covered = Math.abs(shoelace) / 2 * look[0];
                    area += covered;
                    r += covered * look[1];
                    g += covered * look[2];
                    b += covered * look[3];
                }
            }
        }

        //Fraction of `of` square blocks covered
        float share(double of) {
            return of <= 0 ? 0 : (float) Math.min(1, area / of);
        }

        int colour() {
            if (area <= 0) return 0x808080;
            return (int) (r / area) << 16 | (int) (g / area) << 8 | (int) (b / area);
        }
    }

    private static final Direction[] SIDES = {null, Direction.UP, Direction.DOWN, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST};

    //Opaque share and average colour (0-255 each) of the texture pixels between those texture coordinates. Of the
    // most opaque animation frame: phantom tracks are see-through in one of theirs.
    private static double[] sample(TextureAtlasSprite sprite, float u0, float u1, float v0, float v1) {
        var contents = sprite.contents();
        int width = contents.width(), height = contents.height();
        var image = contents.getOriginalImage();
        double spanU = sprite.getU1() - sprite.getU0(), spanV = sprite.getV1() - sprite.getV0();
        int x0 = Mth.clamp((int) Math.floor((u0 - sprite.getU0()) / spanU * width + 1e-3), 0, width - 1);
        int x1 = Mth.clamp((int) Math.ceil((u1 - sprite.getU0()) / spanU * width - 1e-3), x0 + 1, width);
        int y0 = Mth.clamp((int) Math.floor((v0 - sprite.getV0()) / spanV * height + 1e-3), 0, height - 1);
        int y1 = Mth.clamp((int) Math.ceil((v1 - sprite.getV0()) / spanV * height - 1e-3), y0 + 1, height);
        int framesAcross = Math.max(1, image.getWidth() / width);
        int frames = framesAcross * Math.max(1, image.getHeight() / height);
        double[] best = {0, 128, 128, 128};
        for (int frame = 0; frame < frames; frame++) {
            int fx = frame % framesAcross * width, fy = frame / framesAcross * height;
            long r = 0, g = 0, b = 0, alpha = 0;
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    int pixel = image.getPixelRGBA(fx + x, fy + y);
                    int a = pixel >>> 24;
                    //ABGR
                    r += (long) (pixel & 255) * a;
                    g += (long) ((pixel >> 8) & 255) * a;
                    b += (long) ((pixel >> 16) & 255) * a;
                    alpha += a;
                }
            }
            double share = alpha / (255.0 * (x1 - x0) * (y1 - y0));
            if (alpha > 0 && share > best[0]) best = new double[] {share, (double) r / alpha, (double) g / alpha, (double) b / alpha};
        }
        return best;
    }

    //Steam 'n' Rails shows phantom tracks while the player holds something that reveals them
    private static Method findPhantomVisible() {
        try {
            return Class.forName("com.railwayteam.railways.content.custom_tracks.phantom.PhantomSpriteManager")
                    .getMethod("isVisible");
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    private static boolean phantomVisible() {
        if (phantomVisible == null) return false;
        try {
            return (boolean) phantomVisible.invoke(null);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    //Leaving the world, or resources reloaded (the models' textures moved)
    static void clear() {
        chunks.values().forEach(Chunk::free);
        chunks.clear();
        regions.values().forEach(Region::free);
        regions.clear();
        white = null;
        profiles.clear();
        onTerrain.clear();
        indexedVersion = -1;
        indexedDimension = null;
    }
}
