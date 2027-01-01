package io.github.energyice.distanttrains;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.simibubi.create.CreateClient;
import com.simibubi.create.compat.trainmap.TrainMapSync;
import com.simibubi.create.compat.trainmap.TrainMapSyncClient;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import io.github.energyice.distanttrains.link.MapColours;
import net.minecraft.Util;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleUnaryOperator;

//Draws every carriage whose real entity isn't loaded: a box along its track while it's big enough on screen, a dot
// further away. Positions come from Create's train map feed (TrainMapSyncClient), which the server sends to any client
// that keeps requesting it, like an open Xaero/JourneyMap map.
@Mod.EventBusSubscriber(modid = DistantTrains.MOD_ID, value = Dist.CLIENT)
public final class DistantTrainRenderer {
    //The server sends positions every 5 ticks, this is only the starting guess, the real interval is measured
    private static final double DEFAULT_INTERVAL = 5 / 20.0;
    //Without a packet for this long the old snapshots are stale (requests paused, server stalled), start over
    private static final double RESET_GAP = 2;
    //Enough for the spline around the render time (see spline)
    private static final int MAX_SNAPSHOTS = 6;
    //Ahead of the newest packet the position is extrapolated, at most this many packet intervals
    private static final double MAX_EXTRAPOLATION = 1;
    //Create's tracking range for carriage entities (15 chunks)
    private static final double CARRIAGE_TRACKING_RANGE = 15 * 16;
    //Boxes of unseen carriages: how far a carriage reaches past its outer anchor when there's no neighbour to measure
    // against (Create only syncs the anchors: bogey pivots, the bottom of the bogey block)
    private static final double DEFAULT_OVERHANG = 1.5;
    //Air between two carriages: Create needs at least one block between them
    private static final double COUPLING_GAP = 1;
    //Sanity limit, carriages with an odd spacing to their neighbour shouldn't turn into huge boxes
    private static final double MAX_OVERHANG = 16;
    private static final double VIEW_MARGIN = 96;
    //Detail levels of carriages seen up close before, limits in the config (levelLimits); below L3 a dot
    private static final int L0 = 0, L1 = 1, L2 = 2, L3 = 3, DOT = 4;
    //Carriages are looked up while one this long would still be more than a dot
    private static final double MAX_CARRIAGE_LENGTH = 64;
    //Box corners: bit 0 front (leading end), bit 1 right, bit 2 top. Faces as corner quadruples, counter-clockwise
    // seen from outside so back faces get culled: top, bottom, left, right, front end, back end.
    static final int[][] FACES = CarriageShell.FACES;
    //Like the map sprites: white roof, walls in the train's colour. Walls and bottom slightly darker so the shape
    // reads in 3D.
    private static final float[] SHADES = {1, 0.6f, 1, 1, 0.8f, 0.8f};
    private static final int TOP_FACE = 0, FRONT_FACE = 4, BACK_FACE = 5;
    private static final int[] SQUARE = {0, 1, 2, 3};
    private static final int WHITE = 0xFFFFFF;
    //Outline hulls and dots each get their own buffer, drawn with their own depth state (see onRenderLevel)
    private static final BufferBuilder hullBuffer = new BufferBuilder(256);
    private static final BufferBuilder dotBuffer = new BufferBuilder(256);
    //This frame's fog, null for none
    private static Fog fog;
    //The sky's brightness this frame, as the light map has it: 1 by day
    private static float daylight = 1;
    //How bright it is around the carriage being drawn, for what has no light of its own: daylight, less in a tunnel
    private static float brightness = 1;
    //A carriage's light is looked up this often (ms), it can take an upload each time it changes
    private static final long LIGHT_INTERVAL = 100;
    //Reused every frame instead of allocated per train and carriage. Render thread only.
    private static final Set<CarriageKey> loaded = new HashSet<>();
    private static final List<TrainState> states = new ArrayList<>();
    private static final List<ModelDraw> modelDraws = new ArrayList<>();
    private static double[] times = new double[MAX_SNAPSHOTS], points = new double[MAX_SNAPSHOTS], anchors = new double[0], lifts = new double[0];
    private static boolean[] still = new boolean[MAX_SNAPSHOTS], here = new boolean[0], shown = new boolean[0];
    private static final double[] frame = new double[9];
    private static final float[] corners = new float[24];

    private record CarriageKey(UUID train, int index) {}

    //A train that might be on screen. nearest: blocks to its closest carriage
    private record InView(UUID id, TrainState state, double nearest) {}

    private static final List<InView> inView = new ArrayList<>();

    //backwards: the train drives towards its last carriage (see backwards)
    //waiting: Create reports the train standing at a signal (it only does once the train has stopped)
    private record TrainState(float[] positions, List<ResourceKey<Level>> dimensions, boolean backwards, boolean waiting) {}

    //time is a smoothed arrival time in seconds, see addSnapshot
    private record Snapshot(double time, Map<UUID, TrainState> trains) {}

    private static final ArrayDeque<Snapshot> snapshots = new ArrayDeque<>();
    //Last detail level per seen carriage, for the hysteresis in level()
    private static final Map<CarriageKey, Integer> levels = new HashMap<>();
    //Carriages that were on visible terrain last time that was known (see onTerrain)
    private static final Set<CarriageKey> onTerrain = new HashSet<>();
    //The light around a carriage, packed, and when it was looked up
    private record Light(int packed, long time) {}

    private static final Map<CarriageKey, Light> lights = new HashMap<>();
    private static double lastArrival;
    //Start of the previous frame, for the bake budget (CarriageCache.startFrame)
    private static double lastFrame = Double.NaN;
    private static double interval = DEFAULT_INTERVAL;

    //Settings (DistantTrainsConfig), read once per frame. renderDelay: packet intervals far trains are drawn in the
    // past. nearDelay, nearBand: seconds near the real carriages, blocks to get there. box*: map style boxes of unseen
    // carriages. levelLimits: L0-L2 pixels per block, L3 pixels of carriage length.
    private static double renderDelay, nearDelay, nearBand, boxWidth, boxHeight, dotPixels, outlinePixels, depthBias,
            hysteresis, boxMinPixels;
    private static final double[] levelLimits = new double[4];
    private static boolean showDots, unseenBoxes, lodFog;
    private static final boolean DISTANT_HORIZONS = ModList.get().isLoaded("distanthorizons");

    private DistantTrainRenderer() {}

    private static void loadSettings() {
        var config = DistantTrainsConfig.client();
        renderDelay = config.smoothing.getF();
        nearDelay = config.handoverDelay.getF();
        nearBand = config.handoverDistance.getF();
        boxWidth = config.unseenWidth.getF();
        boxHeight = config.unseenHeight.getF();
        dotPixels = config.dotSize.getF();
        outlinePixels = config.unseenOutline.getF();
        depthBias = config.depthBias.getF();
        hysteresis = config.hysteresis.getF();
        boxMinPixels = config.boxMinimum.getF();
        levelLimits[L0] = config.fullDetail.getF();
        levelLimits[L1] = config.shell.getF();
        levelLimits[L2] = config.outline.getF();
        levelLimits[L3] = config.box.getF();
        showDots = config.dots.get();
        unseenBoxes = config.unseenBoxes.get();
        lodFog = config.lodFog.get();
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        //Also in the main menu, its Config button changes settings too
        DistantTrainsConfig.syncPreset();
        if (Minecraft.getInstance().level == null) return;
        if (!DistantTrainsConfig.client().enabled.get()) return;
        //Sends a request every 5th call, the server keeps sending while requests keep coming
        TrainMapSyncClient.requestData();
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        TrainMapSyncClient.stopRequesting();
        snapshots.clear();
        levels.clear();
        onTerrain.clear();
        lights.clear();
        LodTerrain.clear();
        if (DistantTrains.IS_DEV_BUILD) DistantTracks.clear();
        CarriageCache.clear();
    }

    //Called by TrainMapSyncClientMixin for every train map packet the client applies (on the main thread). The server
    // sends one every 5 ticks, so consecutive snapshots are always one such step apart.
    public static void onTrainMapPacket() {
        addSnapshot(Util.getNanos() / 1e9);
    }

    //Snapshot interpolation: packets arrive roughly every 5 ticks but with jitter (network, server lag), lerping
    // straight from the previous to the latest packet stops and jumps whenever one is early or late
    private static void addSnapshot(double now) {
        Map<UUID, TrainState> trains = new HashMap<>();
        Snapshot last = snapshots.peekLast();
        for (var train : TrainMapSyncClient.currentData.entrySet()) {
            var entry = train.getValue();
            if (entry.positions == null || entry.dimensions == null) continue;
            //Create mutates the previous positions array on dimension changes, keep our own copy
            boolean waiting = entry.signalState != null && entry.signalState != TrainMapSync.SignalState.NOT_WAITING;
            TrainState before = last == null ? null : last.trains().get(train.getKey());
            trains.put(train.getKey(), new TrainState(entry.positions.clone(), entry.dimensions,
                    backwards(before, entry), waiting));
        }

        double time;
        if (last == null || now - lastArrival > RESET_GAP) {
            snapshots.clear();
            interval = DEFAULT_INTERVAL;
            time = now;
        } else {
            interval += (now - lastArrival - interval) * 0.1;
            //Timestamps follow a steady clock that is only nudged towards the real arrival, so arrival jitter
            // doesn't turn into speed changes of the dots
            double predicted = last.time() + interval;
            time = Math.max(predicted + (now - predicted) * 0.2, last.time() + 1e-3);
        }
        lastArrival = now;
        snapshots.addLast(new Snapshot(time, trains));
        //Trains gone (taken apart, or the world changed) don't need their levels any more
        levels.keySet().removeIf(key -> !trains.containsKey(key.train()));
        onTerrain.removeIf(key -> !trains.containsKey(key.train()));
        lights.keySet().removeIf(key -> !trains.containsKey(key.train()));
        if (snapshots.size() > MAX_SNAPSHOTS) snapshots.removeFirst();
    }

    //Whether a train drives towards its last carriage. Create only keeps track of that on schedules, not for trains
    // driven by hand, so it is read off the movement since the snapshot before: along the first carriage or against
    // it. A standing train keeps its direction, one that hasn't moved yet has Create's.
    private static boolean backwards(TrainState before, TrainMapSync.TrainMapSyncEntry now) {
        if (before == null) return now.backwards;
        float[] from = before.positions(), to = now.positions;
        if (from.length != to.length || to.length < 6 || before.dimensions().isEmpty() || now.dimensions.isEmpty()
                || !Objects.equals(before.dimensions().get(0), now.dimensions.get(0))) return before.backwards();
        double along = 0, length = 0;
        for (int k = 0; k < 3; k++) {
            double axis = to[k] - to[k + 3];
            along += (to[k] - from[k]) * axis;
            length += axis * axis;
        }
        //Less than a centimetre is rounding, far from the world's origin
        return Math.abs(along) < 0.01 * Math.sqrt(length) || length == 0 ? before.backwards() : along < 0;
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !DistantTrainsConfig.client().enabled.get()) return;
        //Its own entry in the profiler (F3 pie chart, Spark), under the level's
        var profiler = mc.getProfiler();
        profiler.push("distanttrains");
        try {
            daylight = mc.level.getSkyDarken(event.getPartialTick()) * 0.95f + 0.05f;
            render(event, mc);
        } finally {
            profiler.pop();
        }
    }

    private static void render(RenderLevelStageEvent event, Minecraft mc) {
        var profiler = mc.getProfiler();
        loadSettings();

        double now = Util.getNanos() / 1e9;
        boolean keep = CarriageCache.startFrame(Double.isNaN(lastFrame) ? 0 : now - lastFrame);
        double keepDistance = DistantTrainsConfig.client().keepDistance.get();
        lastFrame = now;
        if (snapshots.isEmpty() && !DistantTrains.IS_DEV_BUILD) return;

        //Real carriages show up within Create's tracking range, unless the client sees fewer chunks than that
        double entityRange = Math.min(CARRIAGE_TRACKING_RANGE, mc.options.getEffectiveRenderDistance() * 16);

        loaded.clear();
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity instanceof CarriageContraptionEntity carriage) {
                loaded.add(new CarriageKey(carriage.trainId, carriage.carriageIndex));
                //Only now does the client know the carriage's blocks, keep them for when it's far away again
                Vec3 forward = forward(carriage.trainId, carriage.carriageIndex);
                if (forward != null) CarriageCache.capture(carriage, forward);
            }
        }

        Camera camera = event.getCamera();
        var cam = camera.getPosition();
        Vector3f left = camera.getLeftVector(), up = camera.getUpVector();
        Matrix4f pose = event.getPoseStack().last().pose();
        //Blocks per pixel at distance 1: m11 is 1/tan(fov/2), the screen is 2 such units high
        double pixelSize = 2 / (event.getProjectionMatrix().m11() * mc.getWindow().getHeight());
        //GameRendererMixin pushes the far plane out to 65536. A dot past it is pulled in along the view ray and shrunk
        // by the same factor: same spot and size on screen, still clipped and depth tested
        double maxDistance = mc.gameRenderer.getDepthFar() * 0.99;
        var dimension = mc.level.dimension();
        //Trains show where terrain does and fade into its fog: the LOD mod's, or without one the game's own. Voxy
        // first.
        Lod lod = VoxyCompat.view();
        if (lod == null && DISTANT_HORIZONS) lod = DistantHorizonsCompat.view();
        boolean gameTerrain = lod == null;
        if (gameTerrain) lod = gameTerrain(mc);
        fog = gameTerrain || lodFog ? lod.fog() : null;
        //What's on screen: carriages elsewhere are neither drawn nor baked (zooming in turned all of them detailed)
        var culling = new FrustumIntersection(new Matrix4f(event.getProjectionMatrix()).mul(pose));

        profiler.push("tracks");
        modelDraws.clear();
        double nearestDrawn = DistantTrains.IS_DEV_BUILD
                ? DistantTracks.collect(mc, pose, cam, culling, lod, fog, pixelSize, modelDraws) : Double.POSITIVE_INFINITY;

        profiler.popPush("trains");
        BufferBuilder buffer = Tesselator.getInstance().getBuilder();
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        hullBuffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        dotBuffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        var trains = snapshots.isEmpty() ? Map.<UUID, TrainState>of() : snapshots.peekLast().trains();
        inView.clear();
        for (var train : trains.entrySet()) {
            UUID id = train.getKey();
            CarriageCache.trainSeen(id);
            TrainState next = train.getValue();
            double nearest = nearestCarriage(next, cam, dimension);
            if (keep && nearest <= keepDistance) CarriageCache.keep(id, next.positions().length / 6);
            //Most trains of a big network end here: in another dimension, or where no terrain shows
            if (nearest > lod.range()) continue;
            //Most of the rest is behind the camera, leave before working out where exactly each carriage is
            if (!nearView(culling, next, cam, dimension, maxDistance, pixelSize * (lod.blockPixels() + dotPixels))) continue;
            inView.add(new InView(id, next, nearest));
        }
        //Closest first, they get their models first
        inView.sort(Comparator.comparingDouble(InView::nearest));
        for (InView train : inView) {
            UUID id = train.id();
            TrainState next = train.state();
            double nearest = train.nearest();
            int carriages = Math.min(next.positions().length / 6, next.dimensions().size());
            if (!findShown(mc, lod, id, next, carriages)) continue;
            //Far away the train is drawn renderDelay intervals in the past, smooth even when packets come late.
            // Coming up to the real carriages that delay would put it many blocks behind them, so it slides towards
            // nearDelay on the way in, one time for the whole train so its carriages stay together.
            double near = 1 - Mth.clamp((nearest - entityRange) / nearBand, 0, 1);
            double renderTime = now - Mth.lerp(near, interval * renderDelay, nearDelay);
            //The train's snapshots, oldest first, as far back as it kept the same carriages
            states.clear();
            for (Snapshot snapshot : snapshots) {
                TrainState state = snapshot.trains().get(id);
                if (state == null || state.positions().length != next.positions().length) {
                    states.clear();
                    continue;
                }
                times[states.size()] = snapshot.time();
                states.add(state);
            }
            int count = states.size();
            double index = snapshotIndex(times, count, renderTime);
            //Where the train stands still: between two snapshots with the same positions, and after the newest one
            // while it waits at a signal
            for (int s = 0; s < count - 1; s++) still[s] = Arrays.equals(states.get(s).positions(), states.get(s + 1).positions());
            still[count - 1] = next.waiting();

            //Every client knows every train (TrainPacket), including the map colour picked for it
            var clientTrain = CreateClient.RAILWAYS.trains.get(id);
            int colourIndex = clientTrain == null ? 0 : MapColours.index(clientTrain.mapColorIndex);
            int colour = MapColours.WALLS[colourIndex], outline = MapColours.OUTLINES[colourIndex];
            //Interpolated anchors relative to the camera, laid out like Create's: leading xyz, trailing xyz per
            // carriage. Boxes are sized against their neighbours, so all of them first.
            if (anchors.length < carriages * 6) anchors = new double[carriages * 6];
            if (here.length < carriages) here = new boolean[carriages];
            if (lifts.length < carriages) lifts = new double[carriages];
            for (int i = 0; i < carriages; i++) {
                //null when the carriage is in a portal between dimensions
                var carriageDimension = next.dimensions().get(i);
                here[i] = dimension.equals(carriageDimension);
                if (!here[i]) continue;
                for (int k = i * 6; k < i * 6 + 6; k++) {
                    for (int s = count - 1; s >= 0; s--) {
                        var dimensions = states.get(s).dimensions();
                        boolean sameDimension = i < dimensions.size() && carriageDimension.equals(dimensions.get(i));
                        //Before it came through a portal: hold the first position on this side
                        points[s] = sameDimension || s == count - 1 ? states.get(s).positions()[k] : points[s + 1];
                    }
                    double camAxis = k % 3 == 0 ? cam.x : k % 3 == 1 ? cam.y : cam.z;
                    anchors[k] = spline(points, count, index, still) - camAxis;
                }
                //LOD terrain is made of blocks about this big, and its surface rounded up to them: without going up
                // along, trains would sink into it
                double lift = Math.sqrt(Mth.lengthSquared(anchors[i * 6], anchors[i * 6 + 1], anchors[i * 6 + 2])) * pixelSize * lod.blockPixels();
                lifts[i] = lift;
                anchors[i * 6 + 1] += lift;
                anchors[i * 6 + 4] += lift;
            }

            //The carriage the train drives towards gets a white end
            int head = next.backwards() ? carriages - 1 : 0;
            for (int i = 0; i < carriages; i++) {
                if (!here[i] || !shown[i]) continue;
                var key = new CarriageKey(id, i);
                if (loaded.contains(key)) {
                    //Keeps its light up to date, so it has the right one the moment it takes over from the real carriage
                    light(mc, lod, key, cam, lifts[i]);
                    continue;
                }
                int a = i * 6;
                double fx = anchors[a] - anchors[a + 3], fy = anchors[a + 1] - anchors[a + 4], fz = anchors[a + 2] - anchors[a + 5];
                double anchorDistance = Math.sqrt(fx * fx + fy * fy + fz * fz);
                double cx = (anchors[a] + anchors[a + 3]) / 2, cy = (anchors[a + 1] + anchors[a + 4]) / 2, cz = (anchors[a + 2] + anchors[a + 5]) / 2;
                double distance = Math.sqrt(cx * cx + cy * cy + cz * cz);
                if (distance > lod.range()) continue;
                float fogAmount = fog == null ? 0 : fog.amount(cx, cy + boxHeight / 2, cz);
                if (fogAmount >= 0.999f) continue;
                double pixel = distance * pixelSize;
                brightness = daylight;
                //A sphere around the carriage, shrunk towards the camera to within the far plane: that keeps it on the
                // same side of the other planes, they all go through the camera
                double radius = anchorDistance < 1e-3 ? pixel * dotPixels : anchorDistance / 2 + MAX_OVERHANG;
                double shrink = distance > maxDistance / 2 ? maxDistance / 2 / distance : 1;
                if (!culling.testSphere((float) (cx * shrink), (float) ((cy + boxHeight / 2) * shrink), (float) (cz * shrink),
                        (float) (radius * shrink))) continue;
                nearestDrawn = Math.min(nearestDrawn, distance - radius);
                if (anchorDistance < 1e-3) {
                    dot(pose, left, up, cx, cy + boxHeight / 2, cz, pixel, maxDistance, tint(colour, 1, fogAmount));
                    continue;
                }
                fx /= anchorDistance;
                fy /= anchorDistance;
                fz /= anchorDistance;
                //Up tilts with the track on slopes, right is across the track
                double ux = -fx * fy, uy = 1 - fy * fy, uz = -fz * fy;
                double upLength = Math.sqrt(ux * ux + uy * uy + uz * uz);
                ux /= upLength;
                uy /= upLength;
                uz /= upLength;
                double rx = fy * uz - fz * uy, ry = fz * ux - fx * uz, rz = fx * uy - fy * ux;
                frame[0] = fx; frame[1] = fy; frame[2] = fz;
                frame[3] = rx; frame[4] = ry; frame[5] = rz;
                frame[6] = ux; frame[7] = uy; frame[8] = uz;

                //Carriages seen up close before: their own detail levels, by how many pixels a block covers
                double perBlock = 1 / pixel;
                var model = perBlock * MAX_CARRIAGE_LENGTH >= dotPixels ? CarriageCache.model(id, i) : null;
                if (model != null) {
                    var shell = model.shell();
                    float length = shell == null ? 0 : shell.bounds()[1] - shell.bounds()[0];
                    int level = level(perBlock, length, levels.getOrDefault(key, DOT));
                    levels.put(key, level);
                    //Full detail is baked within the bake budget, the lower levels are worked out in the background.
                    // Until they are ready: the shell for full detail, else the map style box below.
                    var fullDetail = level == L0 ? model.fullDetail() : null;
                    if (level == L0 && (fullDetail == null || fullDetail.isEmpty())) level = L1;
                    if (level == L0 || shell != null) {
                        int light = level == DOT ? TrainBuffer.DAYLIGHT : light(mc, lod, key, cam, lifts[i]);
                        switch (level) {
                            case L0 -> modelDraws.add(new ModelDraw(fullDetail, modelView(pose, model, cx, cy, cz, frame), light));
                            case L1 -> modelDraws.add(new ModelDraw(shell.l1(), frameView(pose, cx, cy, cz, frame), light));
                            case L2 -> modelDraws.add(new ModelDraw(shell.l2(), frameView(pose, cx, cy, cz, frame), light));
                            case L3 -> {
                                boundsCorners(corners, cx, cy, cz, frame, shell.bounds(), pixel * boxMinPixels);
                                for (int f = 0; f < FACES.length; f++) {
                                    quad(buffer, pose, corners, FACES[f], false, faceColour(shell, f, fogAmount));
                                }
                            }
                            default -> dot(pose, left, up, cx, cy + boxHeight / 2, cz, pixel, maxDistance, tint(colour, 1, fogAmount));
                        }
                        continue;
                    }
                }

                //Never seen up close: a map style box, a dot once that's too small
                if (!unseenBoxes || pixel * dotPixels > boxWidth) {
                    dot(pose, left, up, cx, cy + boxHeight / 2, cz, pixel, maxDistance, tint(colour, 1, fogAmount));
                    continue;
                }
                light(mc, lod, key, cam, lifts[i]);
                //Each end reaches to the middle of the gap to the neighbouring carriage: the leading end towards
                // the previous carriage's trailing anchor, the trailing end towards the next one's leading anchor
                double front = i > 0 && here[i - 1] ? overhang(anchors, a, a - 3) : Double.NaN;
                double back = i < carriages - 1 && here[i + 1] ? overhang(anchors, a + 3, a + 6) : Double.NaN;
                //Outer ends of the train: assume the carriage is symmetric
                if (Double.isNaN(front)) front = Double.isNaN(back) ? DEFAULT_OVERHANG : back;
                if (Double.isNaN(back)) back = front;

                int headFace = i != head ? -1 : next.backwards() ? BACK_FACE : FRONT_FACE;
                boxCorners(corners, anchors, a, frame, front, back, 0);
                for (int f = 0; f < FACES.length; f++) {
                    int faceColour = f == TOP_FACE || f == headFace ? WHITE : colour;
                    quad(buffer, pose, corners, FACES[f], false, tint(faceColour, SHADES[f], fogAmount));
                }
                //Outline: a slightly bigger box seen from inside (reversed faces), so only its rim around the
                // carriage stays visible. Grown with the distance to stay the same width on screen.
                if (outlinePixels > 0) {
                    boxCorners(corners, anchors, a, frame, front, back, pixel * outlinePixels);
                    int outlineColour = tint(outline, 1, fogAmount);
                    for (int[] face : FACES) {
                        quad(hullBuffer, pose, corners, face, true, outlineColour);
                    }
                }
            }
        }

        if (modelDraws.isEmpty() && buffer.isCurrentBatchEmpty() && hullBuffer.isCurrentBatchEmpty() && dotBuffer.isCurrentBatchEmpty()) {
            buffer.endOrDiscardIfEmpty();
            hullBuffer.endOrDiscardIfEmpty();
            dotBuffer.endOrDiscardIfEmpty();
            profiler.pop();
            return;
        }
        profiler.popPush("depth");
        Matrix4f projection = TrainDepth.begin(mc, event.getProjectionMatrix(), pose, lod, nearestDrawn, depthBias);
        profiler.popPush("models");
        if (!modelDraws.isEmpty()) drawModels(modelDraws, projection);
        modelDraws.clear();

        profiler.popPush("boxes");
        RenderSystem.backupProjectionMatrix();
        RenderSystem.setProjectionMatrix(projection, RenderSystem.getVertexSorting());
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.enableDepthTest();
        RenderSystem.enableCull();
        //Outline hulls first and without depth writes, then the boxes over them. Far away the depth buffer can't
        // tell a box from its hull 4 blocks behind it, letting them compete there made the boxes flicker.
        var hulls = hullBuffer.endOrDiscardIfEmpty();
        if (hulls != null) {
            RenderSystem.depthMask(false);
            BufferUploader.drawWithShader(hulls);
        }
        var boxes = buffer.endOrDiscardIfEmpty();
        if (boxes != null) {
            RenderSystem.depthMask(true);
            BufferUploader.drawWithShader(boxes);
        }
        //Dots: depth tested against the world, no culling, they face the camera anyway
        var dots = dotBuffer.endOrDiscardIfEmpty();
        if (dots != null) {
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            BufferUploader.drawWithShader(dots);
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
        }
        RenderSystem.restoreProjectionMatrix();
        TrainDepth.end(mc);
        profiler.pop();
    }

    //The 8 corners of a carriage box (bit 0 front, bit 1 right, bit 2 top), grown by `grow` on every
    // side. frame: forward, right, up unit vectors.
    private static void boxCorners(float[] corners, double[] anchors, int a, double[] frame, double front, double back,
                                   double grow) {
        for (int c = 0; c < 8; c++) {
            boolean isFront = (c & 1) != 0;
            int end = isFront ? a : a + 3;
            double along = isFront ? front + grow : -back - grow;
            double across = (c & 2) != 0 ? boxWidth / 2 + grow : -boxWidth / 2 - grow;
            double height = (c & 4) != 0 ? boxHeight + grow : -grow;
            for (int k = 0; k < 3; k++) {
                corners[c * 3 + k] = (float) ((anchors[end + k] + frame[k] * along + frame[3 + k] * across + frame[6 + k] * height));
            }
        }
    }

    //Detail level for a seen carriage. Each level holds while its measure stays above its limit; switching to more
    // detail needs hysteresis more than the limit, back to less detail hysteresis less, so a carriage right at a
    // limit doesn't flip back and forth. length: the carriage's measured length in blocks (L3 to dot).
    private static int level(double perBlock, double length, int previous) {
        double[] measure = {perBlock, perBlock, perBlock, perBlock * length};
        for (int level = L0; level <= L3; level++) {
            double limit = levelLimits[level] * (previous <= level ? 1 / hysteresis : hysteresis);
            if (measure[level] >= limit) return level;
        }
        return DOT;
    }

    //The 8 corners of a seen carriage's measured box (bit 0 front, bit 1 right, bit 2 top). bounds: along, across
    // and up ranges from the carriage origin (CarriageShell.Data). Width and height grow to at least minSize, so a
    // distant carriage stays a solid line instead of flickering sub-pixel slivers.
    private static void boundsCorners(float[] corners, double ox, double oy, double oz, double[] frame, float[] bounds,
                                      double minSize) {
        double across0 = bounds[2], across1 = bounds[3], up0 = bounds[4], up1 = bounds[5];
        double grow = Math.max(0, minSize - (across1 - across0)) / 2;
        across0 -= grow;
        across1 += grow;
        grow = Math.max(0, minSize - (up1 - up0)) / 2;
        up0 -= grow;
        up1 += grow;
        for (int c = 0; c < 8; c++) {
            double along = (c & 1) != 0 ? bounds[1] : bounds[0];
            double across = (c & 2) != 0 ? across1 : across0;
            double height = (c & 4) != 0 ? up1 : up0;
            corners[c * 3] = (float) ((ox + frame[0] * along + frame[3] * across + frame[6] * height));
            corners[c * 3 + 1] = (float) ((oy + frame[1] * along + frame[4] * across + frame[7] * height));
            corners[c * 3 + 2] = (float) ((oz + frame[2] * along + frame[5] * across + frame[8] * height));
        }
    }

    //light: packed, for TrainBuffers
    record ModelDraw(Map<RenderType, VertexBuffer> buffers, Matrix4f modelView, int light) {}

    //Model view matrix for things in carriage frame coordinates (along its forward, right, up from the middle of its
    // anchors) -> camera relative world
    private static Matrix4f frameView(Matrix4f pose, double ox, double oy, double oz, double[] frame) {
        var toWorld = new Matrix4f((float) frame[0], (float) frame[1], (float) frame[2], 0, (float) frame[3], (float) frame[4],
                (float) frame[5], 0, (float) frame[6], (float) frame[7], (float) frame[8], 0, (float) ox, (float) oy, (float) oz, 1);
        return new Matrix4f(pose).mul(toWorld);
    }

    //Model view matrix for a carriage's full detail model: contraption coordinates -> carriage frame -> world
    private static Matrix4f modelView(Matrix4f pose, CarriageCache.Model model, double ox, double oy, double oz,
                                      double[] frame) {
        var f = model.forward.getNormal();
        //Contraption -> frame: along = forward . p, across = (forward x up) . p, height = p.y, all from the origin
        var toFrame = new Matrix4f(f.getX(), -f.getZ(), 0, 0, 0, 0, 1, 0, f.getZ(), f.getX(), 0, 0, 0, 0, 0, 1)
                .translate((float) -model.origin.x, (float) -model.origin.y, (float) -model.origin.z);
        return frameView(pose, ox, oy, oz, frame).mul(toFrame);
    }

    //Carriage models with the game's own chunk layers and shaders, so they look like terrain. Fog: the shaders
    // only know vanilla's, so the terrain's is put in its place for these draws (linear, without its curve).
    private static void drawModels(List<ModelDraw> draws, Matrix4f projection) {
        float fogStart = RenderSystem.getShaderFogStart(), fogEnd = RenderSystem.getShaderFogEnd();
        float[] fogColour = RenderSystem.getShaderFogColor().clone();
        FogShape fogShape = RenderSystem.getShaderFogShape();
        if (fog != null) {
            RenderSystem.setShaderFogStart(fog.start());
            RenderSystem.setShaderFogEnd(fog.end());
            RenderSystem.setShaderFogColor(fog.colour()[0], fog.colour()[1], fog.colour()[2]);
            RenderSystem.setShaderFogShape(fog.shape() == Fog.Shape.SPHERE ? FogShape.SPHERE : FogShape.CYLINDER);
        } else {
            //No fog, the game's would hide everything past the render distance
            RenderSystem.setShaderFogStart(Float.MAX_VALUE);
            RenderSystem.setShaderFogEnd(Float.MAX_VALUE);
        }
        //The game's chunk layers in its order (solid first, translucent last), then what block entity renderers used
        Set<RenderType> layers = new LinkedHashSet<>(RenderType.chunkBufferLayers());
        draws.forEach(draw -> layers.addAll(draw.buffers().keySet()));
        for (RenderType layer : layers) {
            if (draws.stream().noneMatch(draw -> draw.buffers().containsKey(layer))) continue;
            layer.setupRenderState();
            ShaderInstance shader = RenderSystem.getShader();
            //A modded render type without a shader of its own can't be drawn this way
            if (shader != null) {
                //Like the game draws its chunks: the shader set up once per layer, then per carriage only its matrix
                setUpShader(shader, projection, layer.mode());
                //Chunk shaders add a chunk offset, the matrix already places the model
                if (shader.CHUNK_OFFSET != null) shader.CHUNK_OFFSET.set(0f, 0f, 0f);
                shader.apply();
                for (ModelDraw draw : draws) {
                    VertexBuffer buffer = draw.buffers().get(layer);
                    if (buffer == null) continue;
                    if (shader.MODEL_VIEW_MATRIX != null) {
                        shader.MODEL_VIEW_MATRIX.set(draw.modelView());
                        shader.MODEL_VIEW_MATRIX.upload();
                    }
                    buffer.bind();
                    if (buffer instanceof TrainBuffer train) train.light(draw.light());
                    buffer.draw();
                }
                shader.clear();
            }
            layer.clearRenderState();
        }
        VertexBuffer.unbind();
        RenderSystem.setShaderFogStart(fogStart);
        RenderSystem.setShaderFogEnd(fogEnd);
        RenderSystem.setShaderFogColor(fogColour[0], fogColour[1], fogColour[2], fogColour[3]);
        RenderSystem.setShaderFogShape(fogShape);
    }

    //What VertexBuffer.drawWithShader sets before each draw, here once for all carriages of a layer
    private static void setUpShader(ShaderInstance shader, Matrix4f projection, VertexFormat.Mode mode) {
        for (int i = 0; i < 12; i++) shader.setSampler("Sampler" + i, RenderSystem.getShaderTexture(i));
        if (shader.PROJECTION_MATRIX != null) shader.PROJECTION_MATRIX.set(projection);
        if (shader.INVERSE_VIEW_ROTATION_MATRIX != null) shader.INVERSE_VIEW_ROTATION_MATRIX.set(RenderSystem.getInverseViewRotationMatrix());
        if (shader.COLOR_MODULATOR != null) shader.COLOR_MODULATOR.set(RenderSystem.getShaderColor());
        if (shader.GLINT_ALPHA != null) shader.GLINT_ALPHA.set(RenderSystem.getShaderGlintAlpha());
        if (shader.FOG_START != null) shader.FOG_START.set(RenderSystem.getShaderFogStart());
        if (shader.FOG_END != null) shader.FOG_END.set(RenderSystem.getShaderFogEnd());
        if (shader.FOG_COLOR != null) shader.FOG_COLOR.set(RenderSystem.getShaderFogColor());
        if (shader.FOG_SHAPE != null) shader.FOG_SHAPE.set(RenderSystem.getShaderFogShape().getIndex());
        if (shader.TEXTURE_MATRIX != null) shader.TEXTURE_MATRIX.set(RenderSystem.getTextureMatrix());
        if (shader.GAME_TIME != null) shader.GAME_TIME.set(RenderSystem.getShaderGameTime());
        if (shader.SCREEN_SIZE != null) {
            var window = Minecraft.getInstance().getWindow();
            shader.SCREEN_SIZE.set((float) window.getWidth(), (float) window.getHeight());
        }
        if (shader.LINE_WIDTH != null && (mode == VertexFormat.Mode.LINES || mode == VertexFormat.Mode.LINE_STRIP)) {
            shader.LINE_WIDTH.set(RenderSystem.getShaderLineWidth());
        }
        RenderSystem.setupShaderLights(shader);
    }

    //Newest known leading direction of a carriage (from its trailing to its leading anchor), null if unknown
    private static Vec3 forward(UUID train, int index) {
        Snapshot newest = snapshots.peekLast();
        TrainState state = newest == null ? null : newest.trains().get(train);
        if (state == null || index < 0 || index * 6 + 6 > state.positions().length) return null;
        float[] p = state.positions();
        int a = index * 6;
        Vec3 forward = new Vec3(p[a] - p[a + 3], p[a + 1] - p[a + 4], p[a + 2] - p[a + 5]);
        return forward.lengthSqr() < 1e-6 ? null : forward;
    }

    //Render time as a position in the train's snapshots: 1.5 is halfway from the second to the third. Past the
    // newest it carries on at the measured packet interval, at most MAX_EXTRAPOLATION snapshots ahead.
    // times: the first count are the snapshots'.
    private static double snapshotIndex(double[] times, int count, double time) {
        int last = count - 1;
        if (time <= times[0]) return 0;
        for (int s = 0; s < last; s++) {
            if (time < times[s + 1]) return s + (time - times[s]) / (times[s + 1] - times[s]);
        }
        return last + Math.min((time - times[last]) / interval, MAX_EXTRAPOLATION);
    }

    //One coordinate of an anchor at a snapshot index, on a Catmull-Rom spline through its snapshot positions. The
    // server sends them at a fixed tick interval, so they are evenly spaced in time. A straight line between two of
    // them cuts every curve short (the carriages wobbled inwards once per packet); the spline follows the arc. Past
    // either end the points are continued quadratically, so a train keeps following a steady curve ahead of the
    // newest packet instead of running straight off it and snapping back.
    // still[s]: the train stands from point s to the next one (or, for the newest point, from then on). It stays put
    // there, and on the way into such a stop it doesn't pass the stop: the curve would overshoot a hard braking train
    // past it, or run it on ahead of the newest packet, and then pull it back.
    // points, still: the first n are the snapshots'.
    static double spline(double[] points, int n, double index, boolean[] still) {
        if (n == 1) return points[0];
        //e[1..n] are the points, e[0] and e[n+1], e[n+2] their continuation
        double[] e = extended;
        System.arraycopy(points, 0, e, 1, n);
        boolean quadratic = n >= 3;
        e[0] = quadratic ? 3 * e[1] - 3 * e[2] + e[3] : 2 * e[1] - e[2];
        e[n + 1] = quadratic ? 3 * e[n] - 3 * e[n - 1] + e[n - 2] : 2 * e[n] - e[n - 1];
        e[n + 2] = quadratic ? 3 * e[n + 1] - 3 * e[n] + e[n - 1] : 2 * e[n + 1] - e[n];
        int i = Math.min((int) Math.floor(index), n - 1);
        if (still[i]) return points[i];
        double t = index - i, p0 = e[i], p1 = e[i + 1], p2 = e[i + 2], p3 = e[i + 3];
        double value = 0.5 * (2 * p1 + (p2 - p0) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t * t + (3 * p1 - p0 - 3 * p2 + p3) * t * t * t);
        if (i < n - 1 && still[i + 1]) value = Mth.clamp(value, Math.min(p1, p2), Math.max(p1, p2));
        return value;
    }

    private static final double[] extended = new double[MAX_SNAPSHOTS + 3];

    //Whether any carriage might be on screen, going by the newest positions with room for its size and for how far
    // behind them it's drawn. grow: what lift and dot size add per block of distance.
    private static boolean nearView(FrustumIntersection culling, TrainState train, Vec3 cam, ResourceKey<Level> dimension,
                                    double maxDistance, double grow) {
        float[] p = train.positions();
        for (int i = 0; i < Math.min(p.length / 6, train.dimensions().size()); i++) {
            if (!dimension.equals(train.dimensions().get(i))) continue;
            int a = i * 6;
            double x = (p[a] + p[a + 3]) / 2 - cam.x, y = (p[a + 1] + p[a + 4]) / 2 - cam.y, z = (p[a + 2] + p[a + 5]) / 2 - cam.z;
            double distance = Math.sqrt(x * x + y * y + z * z);
            //Past the far plane pulled in towards the camera, like when drawing
            double shrink = distance > maxDistance / 2 ? maxDistance / 2 / distance : 1;
            if (culling.testSphere((float) (x * shrink), (float) (y * shrink), (float) (z * shrink),
                    (float) ((VIEW_MARGIN + distance * grow) * shrink))) return true;
        }
        return false;
    }

    //Distance from the camera to the train's closest carriage in this dimension, infinite if none is here
    private static double nearestCarriage(TrainState train, Vec3 cam, ResourceKey<Level> dimension) {
        double nearest = Double.POSITIVE_INFINITY;
        float[] p = train.positions();
        for (int i = 0; i < Math.min(p.length / 6, train.dimensions().size()); i++) {
            if (!dimension.equals(train.dimensions().get(i))) continue;
            int a = i * 6;
            double x = (p[a] + p[a + 3]) / 2 - cam.x, y = (p[a + 1] + p[a + 4]) / 2 - cam.y, z = (p[a + 2] + p[a + 5]) / 2 - cam.z;
            nearest = Math.min(nearest, Math.sqrt(x * x + y * y + z * z));
        }
        return nearest;
    }

    //Distance from an anchor to the middle of the gap to the neighbouring carriage's anchor, minus half the air gap
    private static double overhang(double[] anchors, int anchor, int neighbour) {
        double dx = anchors[neighbour] - anchors[anchor];
        double dy = anchors[neighbour + 1] - anchors[anchor + 1];
        double dz = anchors[neighbour + 2] - anchors[anchor + 2];
        return Mth.clamp((Math.sqrt(dx * dx + dy * dy + dz * dz) - COUPLING_GAP) / 2, 0.5, MAX_OVERHANG);
    }

    //The terrain drawn this frame: it ends at range (blocks), fog null for none. lodTerrain: where the LOD mod has any
    // within that range, null without one. depth: its terrain's depth, null if it can't be had. copyDepth: the game's
    // depth buffer doesn't have it. blockPixels: size of its terrain's blocks on screen.
    record Lod(double range, Fog fog, LodTerrain.Source lodTerrain, TrainDepth.Source depth, boolean copyDepth, double blockPixels) {}

    //Without an LOD mod, or while it draws nothing: the game's render distance and fog
    private static Lod gameTerrain(Minecraft mc) {
        float start = RenderSystem.getShaderFogStart(), end = RenderSystem.getShaderFogEnd();
        Fog fog = end - start > 1 ? VoxyCompat.fog(start, end, RenderSystem.getShaderFogColor().clone(), 1, 0) : null;
        return new Lod(mc.options.getEffectiveRenderDistance() * 16, fog, null, null, false, 0);
    }

    //Works out which of a train's carriages are on terrain that shows (shown), false if none are
    private static boolean findShown(Minecraft mc, Lod lod, UUID id, TrainState train, int carriages) {
        if (shown.length < carriages) shown = new boolean[carriages];
        boolean any = false;
        float[] p = train.positions();
        for (int i = 0; i < carriages; i++) {
            int a = i * 6;
            shown[i] = mc.level.dimension().equals(train.dimensions().get(i)) && onTerrain(mc, lod, new CarriageKey(id, i),
                    Mth.floor((p[a] + p[a + 3]) / 2), Mth.floor((p[a + 2] + p[a + 5]) / 2));
            any |= shown[i];
        }
        return any;
    }

    //Whether the game or the LOD mod has terrain at a carriage's place. While the LOD mod hasn't answered yet, the
    // carriage stays as it was: running into the next cell doesn't make it blink.
    private static boolean onTerrain(Minecraft mc, Lod lod, CarriageKey carriage, int x, int z) {
        Boolean terrain = mc.level.getChunkSource().hasChunk(x >> 4, z >> 4) ? Boolean.TRUE
                : lod.lodTerrain() == null ? Boolean.FALSE : LodTerrain.at(lod.lodTerrain(), x, z);
        if (terrain == null) return onTerrain.contains(carriage);
        if (terrain) onTerrain.add(carriage);
        else onTerrain.remove(carriage);
        return terrain;
    }

    //The light around a carriage, packed, and sets brightness to it. Dark in tunnels, lit by the lamps along the track.
    // lift: how far its anchors were moved up
    private static int light(Minecraft mc, Lod lod, CarriageKey carriage, Vec3 cam, double lift) {
        //Nether and End: no sun to hide from
        if (!mc.level.dimensionType().hasSkyLight()) return TrainBuffer.DAYLIGHT;
        Light last = lights.get(carriage);
        long now = Util.getMillis();
        if (last == null || now - last.time() >= LIGHT_INTERVAL) {
            //At both ends: they are on the track, the middle of a carriage can be inside a wall in a curve. Halfway
            // into a tunnel it is halfway dark.
            int a = carriage.index() * 6;
            int front = lightAt(mc, lod, cam.x + anchors[a], cam.y + anchors[a + 1] - lift, cam.z + anchors[a + 2]);
            int back = lightAt(mc, lod, cam.x + anchors[a + 3], cam.y + anchors[a + 4] - lift, cam.z + anchors[a + 5]);
            //Until the LOD mod has answered it stays as it was
            if (front != LodTerrain.UNKNOWN && back != LodTerrain.UNKNOWN) {
                last = new Light(LightTexture.pack(((front >> 4) + (back >> 4) + 1) / 2, ((front & 15) + (back & 15) + 1) / 2), now);
                lights.put(carriage, last);
            }
        }
        int packed = last == null ? TrainBuffer.DAYLIGHT : last.packed();
        var type = mc.level.dimensionType();
        brightness = Math.max(0.05f, Math.max(daylight * LightTexture.getBrightness(type, LightTexture.sky(packed)),
                LightTexture.getBrightness(type, LightTexture.block(packed))));
        return packed;
    }

    //16 * block light + sky light at an anchor, from the game or else the LOD mod. The brighter of its block and the
    // one above, in case one of them is inside something.
    private static int lightAt(Minecraft mc, Lod lod, double anchorX, double anchorY, double anchorZ) {
        int x = Mth.floor(anchorX), y = Mth.floor(anchorY + 0.5), z = Mth.floor(anchorZ), sky = 0, block = 0;
        boolean loaded = mc.level.getChunkSource().hasChunk(x >> 4, z >> 4);
        if (!loaded && lod.lodTerrain() == null) return LodTerrain.UNKNOWN;
        for (int up = 0; up < 2; up++) {
            if (loaded) {
                var pos = new BlockPos(x, y + up, z);
                sky = Math.max(sky, mc.level.getBrightness(LightLayer.SKY, pos));
                block = Math.max(block, mc.level.getBrightness(LightLayer.BLOCK, pos));
            } else {
                int light = LodTerrain.light(lod.lodTerrain(), x, y + up, z);
                if (light == LodTerrain.UNKNOWN) return light;
                sky = Math.max(sky, light & 15);
                block = Math.max(block, light >> 4);
            }
        }
        return block << 4 | sky;
    }

    //The terrain's fog, so carriages fade exactly like the terrain they're on. colour: rgb 0..1. curve: the fog amount
    // at t, the distance's fraction from start to end, not clamped.
    record Fog(float start, float end, float[] colour, Shape shape, DoubleUnaryOperator curve) {
        //How distance is measured: straight, vanilla's cylinder (horizontal or vertical, whichever is larger), or
        // horizontal only
        enum Shape { SPHERE, CYLINDER, HORIZONTAL }

        float amount(double x, double y, double z) {
            double horizontal = Math.sqrt(x * x + z * z);
            double distance = switch (shape) {
                case SPHERE -> Math.sqrt(x * x + y * y + z * z);
                case CYLINDER -> Math.max(horizontal, Math.abs(y));
                case HORIZONTAL -> horizontal;
            };
            return (float) Mth.clamp(curve.applyAsDouble((distance - start) / (end - start)), 0, 1);
        }
    }

    //A measured box's face: as dark as its surroundings, what glows on it keeps its brightness
    private static int faceColour(CarriageCache.Shell shell, int face, float fogAmount) {
        int rgb = tint(shell.faceColours()[face], 1, fogAmount);
        if (shell.glowColours() == null) return rgb;
        int glow = shell.glowColours()[face], result = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            float lit = ((glow >> shift) & 255) * (1 - fogAmount);
            result |= Math.max((rgb >> shift) & 255, Math.round(lit)) << shift;
        }
        return result;
    }

    //colour darkened by shade and by how dark it is there, then mixed into the fog by fogAmount. These are
    // drawn without the game's light map, without this they glow at night and in tunnels.
    private static int tint(int colour, float shade, float fogAmount) {
        int rgb = 0;
        for (int channel = 0; channel < 3; channel++) {
            int shift = 16 - channel * 8;
            float value = ((colour >> shift) & 255) * shade * brightness;
            if (fogAmount > 0) value = Mth.lerp(fogAmount, value, fog.colour()[channel] * 255);
            rgb |= Mth.clamp(Math.round(value), 0, 255) << shift;
        }
        return rgb;
    }

    //reversed: emit the corners in the opposite order, turning the face inwards
    private static void quad(BufferBuilder buffer, Matrix4f pose, float[] corners, int[] face, boolean reversed, int rgb) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        for (int n = 0; n < 4; n++) {
            int corner = face[reversed ? 3 - n : n];
            buffer.vertex(pose, corners[corner * 3], corners[corner * 3 + 1], corners[corner * 3 + 2]).color(r, g, b, 255).endVertex();
        }
    }

    //A square in the train's colour, dotPixels wide on screen. No outline: a few pixels of outline on a few pixels
    // of dot just turns it black. pixel: blocks per pixel at its distance.
    private static void dot(Matrix4f pose, Vector3f left, Vector3f up, double x, double y, double z, double pixel,
                            double maxDistance, int colour) {
        //Past the far plane it is pulled in along the view ray and shrunk by the same factor: same spot and size on
        // screen, still clipped and depth tested
        if (!showDots) return;
        double distance = Math.sqrt(x * x + y * y + z * z);
        double scale = distance > maxDistance ? maxDistance / distance : 1;
        square(pose, left, up, x * scale, y * scale, z * scale, pixel * dotPixels * scale, colour);
    }

    //Camera facing square centred on a camera relative point
    private static void square(Matrix4f pose, Vector3f left, Vector3f up, double x, double y, double z, double size, int colour) {
        float h = (float) size * 0.5f;
        float px = (float) x, py = (float) y, pz = (float) z;
        float lx = left.x() * h, ly = left.y() * h, lz = left.z() * h;
        float ux = up.x() * h, uy = up.y() * h, uz = up.z() * h;
        float[] corners = {px + lx + ux, py + ly + uy, pz + lz + uz, px + lx - ux, py + ly - uy, pz + lz - uz,
                px - lx - ux, py - ly - uy, pz - lz - uz, px - lx + ux, py - ly + uy, pz - lz + uz};
        //Laid flat along the view rays, which changes nothing on screen: standing up, a big dot of a train in a tunnel
        // would stick out of the ground. Up to a tenth of the distance, seen from the side it can't lie flat.
        for (int c = 0; c < corners.length; c += 3) {
            float flat = corners[c + 1] == 0 ? 1 : Mth.clamp(py / corners[c + 1], 0.9f, 1.1f);
            for (int k = c; k < c + 3; k++) corners[k] *= flat;
        }
        quad(dotBuffer, pose, corners, SQUARE, false, colour);
    }
}
