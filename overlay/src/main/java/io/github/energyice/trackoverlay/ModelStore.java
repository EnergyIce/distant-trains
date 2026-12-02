package io.github.energyice.trackoverlay;

import com.mojang.logging.LogUtils;
import de.bluecolored.bluemap.api.WebApp;
import io.github.energyice.distanttrains.link.CarriageModelFormat;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.CRC32;

//Carriage models baked by players' clients (CarriageModelFormat), checked and rewritten here, kept in the world folder
// and published into BlueMap's webroot for the web script:
//   <world>/bluemap_trackoverlay/models/<train>-<index>.dtm
//   <webroot>/assets/bluemap_trackoverlay/models/<train>-<index>.dtm
// Files are written on the worker thread, versions are read from any thread.
final class ModelStore {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String EXTENSION = ".dtm";
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    private final Path dir;
    //"<train>-<index>" -> version (a checksum of the file, so browsers fetch it again when it changes)
    private final Map<String, Integer> versions = new ConcurrentHashMap<>();

    ModelStore(Path dir) {
        this.dir = dir;
    }

    //The models of earlier runs
    void load() {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(EXTENSION)) continue;
                versions.put(name.substring(0, name.length() - EXTENSION.length()), version(Files.readAllBytes(file)));
            }
        } catch (IOException e) {
            LOGGER.warn("Couldn't read the stored carriage models", e);
        }
    }

    boolean has(String train, int index) {
        return versions.containsKey(train + "-" + index);
    }

    //0 for none
    int version(String train, int index) {
        return versions.getOrDefault(train + "-" + index, 0);
    }

    //A checked model, published right away while BlueMap runs (webApp not null). Worker thread.
    void put(String train, int index, byte[] model, WebApp webApp) throws IOException {
        String name = train + "-" + index;
        WebData.write(dir.resolve(name + EXTENSION), model);
        if (webApp != null) WebData.write(webDir(webApp).resolve(name + EXTENSION), model);
        versions.put(name, version(model));
    }

    //All stored models into the webroot, anything else there removed: when BlueMap (re)loads. Worker thread.
    void publish(WebApp webApp) {
        Path web = webDir(webApp);
        try {
            Files.createDirectories(web);
            try (Stream<Path> files = Files.list(web)) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(EXTENSION) || !versions.containsKey(name.substring(0, name.length() - EXTENSION.length()))) {
                        Files.deleteIfExists(file);
                    }
                }
            }
            for (String name : versions.keySet()) {
                Path source = dir.resolve(name + EXTENSION), target = web.resolve(name + EXTENSION);
                if (Files.isRegularFile(source)) WebData.write(target, Files.readAllBytes(source));
            }
        } catch (IOException e) {
            LOGGER.warn("Couldn't publish the carriage models to BlueMap", e);
        }
    }

    //Drops the models of trains that are gone (disassembled trains come back with new ids). Worker thread.
    void retain(Set<String> trains, WebApp webApp) {
        for (String name : versions.keySet()) {
            if (trains.contains(name.substring(0, name.lastIndexOf('-')))) continue;
            versions.remove(name);
            try {
                Files.deleteIfExists(dir.resolve(name + EXTENSION));
                if (webApp != null) Files.deleteIfExists(webDir(webApp).resolve(name + EXTENSION));
            } catch (IOException e) {
                LOGGER.debug("Couldn't delete an old carriage model", e);
            }
        }
    }

    //An upload from a client, rebuilt from what checked out: numbers in range, the sheet a plain PNG of the size it
    // claims, re-encoded so nothing but its pixels reaches the map. IOException for anything else.
    static byte[] check(byte[] upload) throws IOException {
        var model = CarriageModelFormat.decode(upload);
        byte[] png = model.png();
        if (png.length < 24 || !Arrays.equals(Arrays.copyOf(png, 8), PNG_SIGNATURE)
                || !new String(png, 12, 4, StandardCharsets.US_ASCII).equals("IHDR")) {
            throw new IOException("sheet isn't a PNG");
        }
        //Its size before decoding anything, so a lying header can't make us allocate a huge image
        int width = ByteBuffer.wrap(png, 16, 4).getInt(), height = ByteBuffer.wrap(png, 20, 4).getInt();
        if (width != model.sheetWidth() || height != model.sheetHeight()) throw new IOException("sheet size doesn't match");
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null || image.getWidth() != width || image.getHeight() != height) throw new IOException("unreadable sheet");
        BufferedImage clean = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        clean.setRGB(0, 0, width, height, image.getRGB(0, 0, width, height, null, 0, width), 0, width);
        var out = new ByteArrayOutputStream();
        ImageIO.write(clean, "png", out);
        return CarriageModelFormat.encode(new CarriageModelFormat.Model(width, height, out.toByteArray(), model.groups()));
    }

    private static Path webDir(WebApp webApp) {
        return webApp.getWebRoot().resolve(WebData.ASSETS).resolve("models");
    }

    private static int version(byte[] model) {
        var crc = new CRC32();
        crc.update(model);
        return Math.max(1, (int) (crc.getValue() & 0x7FFFFFFF));
    }
}
