package io.github.energyice.distanttrains.bluemap;

import com.flowpowered.math.vector.Vector3d;
import com.mojang.logging.LogUtils;
import com.simibubi.create.Create;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import io.github.energyice.distanttrains.DistantTrains;
import io.github.energyice.distanttrains.DistantTrainsConfig;
import io.github.energyice.distanttrains.DistantTrainsNetwork;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

//Create's tracks, trains and stations on BlueMap. Reads Create's state on the server thread and hands it to a
// worker thread, which writes the files the web app reads (WebData) and the station markers. Carriage models come
// from players' clients (ModelUploads, ModelStore). Only loaded with BlueMap installed.
public final class BlueMapTrains {
    private static final Logger LOGGER = LogUtils.getLogger();
    //Marker sets: stations as markers; tracks and trains are empty sets the web script hangs its layers into, so
    // BlueMap's marker menu switches them on and off
    private static final String TRACKS = "distanttrains-tracks", TRAINS = "distanttrains-trains", STATIONS = "distanttrains-stations";

    private static BlueMapTrains running;

    private final MinecraftServer server;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Distant Trains BlueMap");
        thread.setDaemon(true);
        return thread;
    });
    private final Consumer<BlueMapAPI> onEnable = this::onEnable, onDisable = this::onDisable;
    private final CarriageBounds bounds = new CarriageBounds();
    private final ModelStore models;
    private final ModelUploads uploads = new ModelUploads();

    private volatile BlueMapAPI api;
    //Server thread only
    private int ticks;
    private long trackSignature;
    private WebData.Style style;
    private long trackVersion;
    private boolean forceTracks = true;
    //Worker thread only
    private final Map<String, List<RailwayData.Station>> shownStations = new HashMap<>();

    private BlueMapTrains(MinecraftServer server) {
        this.server = server;
        models = new ModelStore(server.getWorldPath(LevelResource.ROOT).resolve(DistantTrains.MOD_ID).resolve("models"));
        models.load();
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((ServerStartedEvent event) -> {
            running = new BlueMapTrains(event.getServer());
            DistantTrainsNetwork.modelReceiver = running::onModelPart;
            BlueMapAPI.onEnable(running.onEnable);
            BlueMapAPI.onDisable(running.onDisable);
        });
        MinecraftForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> {
            if (running == null) return;
            DistantTrainsNetwork.modelReceiver = null;
            BlueMapAPI.unregisterListener(running.onEnable);
            BlueMapAPI.unregisterListener(running.onDisable);
            running.worker.shutdown();
            running = null;
        });
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END && running != null) running.tick();
        });
        MinecraftForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedOutEvent event) -> {
            if (running != null) running.uploads.forget(event.getEntity().getUUID());
        });
    }

    //BlueMap (re)loaded: its maps and marker sets are new
    private void onEnable(BlueMapAPI api) {
        String version = ModList.get().getModContainerById(DistantTrains.MOD_ID)
                .map(mod -> mod.getModInfo().getVersion().toString()).orElse("0");
        worker.execute(() -> {
            try {
                WebData.install(api.getWebApp(), version);
            } catch (Exception e) {
                LOGGER.error("Couldn't put the train map files into BlueMap's webroot", e);
            }
            shownStations.clear();
            models.publish(api.getWebApp());
            for (BlueMapMap map : api.getMaps()) {
                map.getMarkerSets().put(TRACKS, markerSet("Create tracks"));
                map.getMarkerSets().put(TRAINS, markerSet("Create trains"));
                map.getMarkerSets().put(STATIONS, markerSet("Create stations"));
            }
        });
        server.execute(() -> forceTracks = true);
        this.api = api;
    }

    private void onDisable(BlueMapAPI api) {
        this.api = null;
    }

    private static MarkerSet markerSet(String label) {
        return MarkerSet.builder().label(label).toggleable(true).defaultHidden(false).build();
    }

    private void tick() {
        BlueMapAPI api = this.api;
        if (api == null) return;
        var config = DistantTrainsConfig.server();
        boolean enabled = config.bluemapEnabled.get();
        var style = new WebData.Style(enabled && config.flatView.get(), enabled && config.view3d.get(),
                config.trackWidth.getF(), config.trackHeight.getF());
        if (enabled && config.measureCarriages.get()) bounds.tick(server, config.measurePerTick.get());
        boolean fullDetail = enabled && config.view3d.get() && config.fullDetail.get();
        if (fullDetail) uploads.tick(server, models, config.modelPermission.get());
        ticks++;

        boolean checkTracks = forceTracks || !style.equals(this.style) || ticks % config.trackTicks.get() == 0;
        boolean updateLive = ticks % config.trainTicks.get() == 0;
        if (!checkTracks && !updateLive) return;

        Map<String, List<BlueMapMap>> maps = mapsByDimension(api);
        Map<String, List<RailwayData.Path>> tracks = null;
        Map<String, RailwayData.Live> live = null;
        try {
            if (checkTracks) {
                long signature = RailwayData.trackSignature();
                if (forceTracks || signature != trackSignature || !style.equals(this.style)) {
                    tracks = enabled ? RailwayData.tracks(config.curveSpacing.getF()) : Map.of();
                    trackSignature = signature;
                    this.style = style;
                    forceTracks = false;
                    trackVersion++;
                }
            }
            if (updateLive || tracks != null) {
                live = enabled ? RailwayData.live(server, config.measureCarriages.get() ? bounds : null) : Map.of();
                bounds.retain(Create.RAILWAYS.trains.keySet());
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Couldn't read Create's railways for BlueMap", e);
            return;
        }

        //Every train, also those between dimensions, whose models stay
        var trainIds = new HashSet<String>();
        if (live != null) for (var id : Create.RAILWAYS.trains.keySet()) trainIds.add(id.toString());
        WebData.ModelVersions modelVersions = fullDetail ? models::version : (train, index) -> 0;
        var writeTracks = tracks;
        var writeLive = live;
        long version = trackVersion;
        int interval = config.trainTicks.get() * 50;
        boolean stations = enabled && config.stations.get();
        worker.execute(() -> {
            try {
                for (var entry : maps.entrySet()) {
                    String dimension = entry.getKey();
                    if (writeTracks != null) {
                        WebData.writeTracks(api.getWebApp(), entry.getValue(), version, style,
                                writeTracks.getOrDefault(dimension, List.of()));
                    }
                    if (writeLive != null) {
                        var here = writeLive.get(dimension);
                        var shown = stations && here != null ? here.stations() : List.<RailwayData.Station>of();
                        WebData.writeLive(api.getWebApp(), entry.getValue(), version, interval, here == null ? List.of() : here.trains(), shown,
                                modelVersions);
                        updateStations(dimension, entry.getValue(), shown);
                        updateTrains(entry.getValue(), here == null ? List.of() : here.trains());
                    }
                }
                if (writeLive != null) models.retain(trainIds, api.getWebApp());
            } catch (Exception e) {
                LOGGER.warn("Couldn't update the train map for BlueMap", e);
            }
        });
    }

    //A part of a carriage model from a client: a complete one is checked and stored on the worker
    private void onModelPart(ServerPlayer player, DistantTrainsNetwork.ModelPart part) {
        byte[] upload = uploads.onPart(player, part);
        if (upload == null) return;
        var id = part.id();
        String from = player.getGameProfile().getName();
        BlueMapAPI api = this.api;
        worker.execute(() -> {
            boolean accepted = false;
            try {
                models.put(id.train().toString(), id.index(), ModelStore.check(upload), api == null ? null : api.getWebApp());
                accepted = true;
            } catch (IOException e) {
                LOGGER.warn("Rejected the model of carriage {} of train {} sent by {}: {}", id.index(), id.train(), from, e.getMessage());
            }
            boolean result = accepted;
            server.execute(() -> uploads.checked(id, result));
        });
    }

    //Station markers for BlueMap's search and marker list, touched only when the stations of a dimension changed.
    // Invisible: the web script draws Create's arrows itself, one pixel per block like trains.
    private void updateStations(String dimension, List<BlueMapMap> maps, List<RailwayData.Station> stations) {
        if (Objects.equals(shownStations.get(dimension), stations)) return;
        shownStations.put(dimension, stations);
        for (BlueMapMap map : maps) {
            MarkerSet set = map.getMarkerSets().get(STATIONS);
            if (set == null) continue;
            var markers = set.getMarkers();
            var ids = new HashSet<String>();
            for (var station : stations) {
                String id = "station-" + station.id();
                ids.add(id);
                var marker = new POIMarker(station.name(), new Vector3d(station.x(), station.y() + 1, station.z()));
                marker.setDetail("<b>" + escape(station.name()) + "</b>");
                marker.setIcon(WebData.ASSETS + "blank.png", 0, 0);
                markers.put(id, marker);
            }
            markers.keySet().retainAll(ids);
        }
    }

    //Trains as invisible markers at their head, so BlueMap's search and marker list find them; their popup shows
    // Create's train tooltip. The web script draws the trains themselves.
    private void updateTrains(List<BlueMapMap> maps, List<RailwayData.Train> trains) {
        for (BlueMapMap map : maps) {
            MarkerSet set = map.getMarkerSets().get(TRAINS);
            if (set == null) continue;
            var markers = set.getMarkers();
            var ids = new HashSet<String>();
            for (var train : trains) {
                if (train.carriages().isEmpty()) continue;
                double[] a = train.carriages().get(train.backwards() ? train.carriages().size() - 1 : 0).anchors();
                String id = "train-" + train.id();
                ids.add(id);
                var marker = new POIMarker(train.name(), new Vector3d((a[0] + a[3]) / 2, (a[1] + a[4]) / 2 + 2, (a[2] + a[5]) / 2));
                marker.setIcon(WebData.ASSETS + "blank.png", 0, 0);
                marker.setDetail(infoHtml(train.info()));
                markers.put(id, marker);
            }
            markers.keySet().retainAll(ids);
        }
    }

    //The train's lines for BlueMap's marker popup, laid out like the web script's hover box
    private static String infoHtml(List<RailwayData.Info> info) {
        var html = new StringBuilder();
        for (var line : info) {
            String text = escape(line.text());
            switch (line.role()) {
                case "name" -> html.append("<b>").append(text).append("</b><hr>");
                case "warning" -> html.append("<div style=\"color:#ffae60\">").append(text).append("</div>");
                default -> html.append("<div>").append(text).append("</div>");
            }
        }
        return html.toString();
    }

    //Marker details are HTML, station names are whatever players typed
    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    //Dimension id -> the BlueMap maps showing it
    private Map<String, List<BlueMapMap>> mapsByDimension(BlueMapAPI api) {
        Map<String, List<BlueMapMap>> result = new HashMap<>();
        for (ServerLevel level : server.getAllLevels()) {
            api.getWorld(level).ifPresent(world -> {
                if (!world.getMaps().isEmpty()) result.put(level.dimension().location().toString(), new ArrayList<>(world.getMaps()));
            });
        }
        return result;
    }
}
