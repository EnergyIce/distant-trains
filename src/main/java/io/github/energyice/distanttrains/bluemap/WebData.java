package io.github.energyice.distanttrains.bluemap;

import com.google.gson.stream.JsonWriter;
import com.simibubi.create.Create;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.WebApp;
import io.github.energyice.distanttrains.DistantTrains;
import io.github.energyice.distanttrains.MapColours;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

//What BlueMap's web app gets from us, in its webroot:
//  assets/distanttrains/distanttrains.js            the map layers, registered with the web app
//  assets/distanttrains/trainmap_sprite_sheet.png   Create's train map art, copied from Create
//  assets/distanttrains/widgets.png                 Create's gui sheet: the train map's signal sign and station arrows
//  assets/distanttrains/blank.png                   invisible marker icon for trains and stations (the script draws them)
//  assets/distanttrains/data/<map>/tracks.json      track runs and style, rewritten when they change
//  assets/distanttrains/data/<map>/live.json        trains and stations, rewritten every update
//  assets/distanttrains/models/                     carriage models baked by players' clients (ModelStore)
final class WebData {
    static final String ASSETS = "assets/distanttrains/";
    private static final int FORMAT = 1;

    private WebData() {}

    static void install(WebApp webApp, String version) throws IOException {
        Path dir = webApp.getWebRoot().resolve(ASSETS);
        Files.createDirectories(dir);
        copy(WebData.class, "/assets/" + DistantTrains.MOD_ID + "/web/distanttrains.js", dir.resolve("distanttrains.js"));
        copy(Create.class, "/assets/create/textures/gui/trainmap_sprite_sheet.png", dir.resolve("trainmap_sprite_sheet.png"));
        copy(Create.class, "/assets/create/textures/gui/widgets.png", dir.resolve("widgets.png"));
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png", dir.resolve("blank.png").toFile());
        //The script's own hash too, so browsers fetch it again after any change, not only new versions
        String hash = Integer.toHexString(java.util.Arrays.hashCode(Files.readAllBytes(dir.resolve("distanttrains.js"))));
        webApp.registerScript(ASSETS + "distanttrains.js?v=" + version + "-" + hash);
    }

    //From the jar of the mod that `owner` belongs to
    private static void copy(Class<?> owner, String resource, Path target) throws IOException {
        try (InputStream in = owner.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Missing " + resource);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    //Style as in the server config, so the web app needs no settings of its own
    record Style(boolean flat, boolean view3d, double trackWidth, double trackHeight) {}

    static void writeTracks(WebApp webApp, List<BlueMapMap> maps, long version, Style style, List<RailwayData.Path> paths)
            throws IOException {
        StringWriter out = new StringWriter();
        try (JsonWriter w = new JsonWriter(out)) {
            w.beginObject();
            w.name("format").value(FORMAT);
            w.name("version").value(version);
            w.name("flat").value(style.flat());
            w.name("view3d").value(style.view3d());
            w.name("trackWidth").value(style.trackWidth());
            w.name("trackHeight").value(style.trackHeight());
            //Create's train map colours by map colour index: walls and outlines
            w.name("walls");
            colours(w, MapColours.WALLS);
            w.name("outlines");
            colours(w, MapColours.OUTLINES);
            w.name("paths").beginArray();
            for (var path : paths) {
                w.beginObject();
                w.name("points");
                numbers(w, path.points(), 100);
                if (path.normals() != null) {
                    w.name("normals");
                    numbers(w, path.normals(), 1000);
                }
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        for (var map : maps) write(dataDir(webApp, map).resolve("tracks.json"), out.toString());
    }

    //Version of a carriage's full-detail model, 0 for none
    interface ModelVersions {
        int version(String train, int index);
    }

    //interval: milliseconds between updates, the web app moves trains over that time
    static void writeLive(WebApp webApp, List<BlueMapMap> maps, long trackVersion, int interval, List<RailwayData.Train> trains,
                          List<RailwayData.Station> stations, ModelVersions models) throws IOException {
        StringWriter out = new StringWriter();
        try (JsonWriter w = new JsonWriter(out)) {
            w.beginObject();
            w.name("format").value(FORMAT);
            w.name("trackVersion").value(trackVersion);
            w.name("interval").value(interval);
            w.name("trains").beginArray();
            for (var train : trains) {
                w.beginObject();
                w.name("id").value(train.id());
                w.name("name").value(train.name());
                w.name("colour").value(train.colour());
                if (train.derailed()) w.name("derailed").value(true);
                if (train.backwards()) w.name("backwards").value(true);
                if (train.signal()) w.name("signal").value(true);
                w.name("info").beginArray();
                for (var line : train.info()) {
                    w.beginArray();
                    w.value(line.text());
                    w.value(line.role());
                    w.endArray();
                }
                w.endArray();
                w.name("carriages").beginArray();
                for (int i = 0; i < train.carriages().size(); i++) {
                    var carriage = train.carriages().get(i);
                    w.beginObject();
                    w.name("anchors");
                    numbers(w, carriage.anchors(), 1000);
                    w.name("spacing").value(carriage.spacing());
                    if (carriage.bounds() != null) {
                        w.name("bounds").beginArray();
                        for (float v : carriage.bounds()) w.value(Math.round(v * 1000) / 1000.0);
                        w.endArray();
                    }
                    int model = models.version(train.id(), i);
                    if (model > 0) w.name("model").value(model);
                    w.endObject();
                }
                w.endArray();
                w.endObject();
            }
            w.endArray();
            w.name("stations").beginArray();
            for (var station : stations) {
                w.beginObject();
                w.name("id").value(station.id());
                w.name("name").value(station.name());
                w.name("pos");
                numbers(w, new double[]{station.x(), station.y(), station.z()}, 100);
                w.name("rotation").value(station.rotation());
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        for (var map : maps) write(dataDir(webApp, map).resolve("live.json"), out.toString());
    }

    static Path dataDir(WebApp webApp, BlueMapMap map) {
        return webApp.getWebRoot().resolve(ASSETS).resolve("data").resolve(map.getId());
    }

    private static void colours(JsonWriter w, int[] colours) throws IOException {
        w.beginArray();
        for (int colour : colours) w.value(colour);
        w.endArray();
    }

    //Rounded to 1/scale, whole numbers without a fraction
    private static void numbers(JsonWriter w, double[] values, double scale) throws IOException {
        w.beginArray();
        for (double v : values) {
            double r = Math.round(v * scale) / scale;
            if (r == Math.rint(r)) w.value((long) r);
            else w.value(r);
        }
        w.endArray();
    }

    private static void write(Path file, String content) throws IOException {
        write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    //Readers never see half a file
    static void write(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, content);
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
