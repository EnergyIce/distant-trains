package io.github.energyice.distanttrains.link;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

//A baked carriage as the BlueMap web script draws it: quads in the carriage's frame (x along it, y up, z to its right,
// from the middle of its bogeys), textured from one PNG sheet, with the game's shading baked into their colours.
// Made by a client (CarriageExport), checked and rewritten by the server before anyone else sees it. Gzipped,
// little endian, every array starting on 4 bytes:
//   "DTM1", u16 sheet width, u16 sheet height, u32 PNG length, PNG, padding, u32 group count,
//   per group: u32 flags (1: translucent), u32 quad count,
//   per group: f32 positions[quads * 4 * 3], f32 uvs[quads * 4 * 2] (0..1 on the sheet, v down),
//              u8 colours[quads * 4 * 4] (rgba), u8 block light[quads * 4] (0..15)
public final class CarriageModelFormat {
    public static final int MAX_SHEET = 2048, MAX_GROUPS = 8, MAX_QUADS = 1 << 18;
    //Further from the bogeys' middle than any carriage reaches
    public static final float MAX_REACH = 256;
    public static final int MAX_COMPRESSED = 8 << 20;
    private static final int MAX_RAW = 64 << 20;
    private static final byte[] MAGIC = "DTM1".getBytes(StandardCharsets.US_ASCII);
    public static final int TRANSLUCENT = 1;

    public record Group(int flags, float[] positions, float[] uvs, byte[] colours, byte[] light) {
        public int quads() {
            return light.length / 4;
        }
    }

    public record Model(int sheetWidth, int sheetHeight, byte[] png, List<Group> groups) {}

    private CarriageModelFormat() {}

    public static byte[] encode(Model model) throws IOException {
        int size = 12 + pad(model.png().length) + 4;
        for (Group group : model.groups()) size += 8 + group.quads() * (4 * 12 + 4 * 8 + 4 * 4 + 4);
        ByteBuffer out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        out.put(MAGIC).putShort((short) model.sheetWidth()).putShort((short) model.sheetHeight());
        out.putInt(model.png().length).put(model.png());
        out.position(12 + pad(model.png().length));
        out.putInt(model.groups().size());
        for (Group group : model.groups()) out.putInt(group.flags()).putInt(group.quads());
        for (Group group : model.groups()) {
            for (float v : group.positions()) out.putFloat(v);
            for (float v : group.uvs()) out.putFloat(v);
            out.put(group.colours()).put(group.light());
        }
        var bytes = new ByteArrayOutputStream(size / 2);
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(out.array(), 0, out.position());
        }
        return bytes.toByteArray();
    }

    //Reads gzipped data from an untrusted source: any malformed or out of range content is an IOException, values
    // that only need bounds (uvs, light) are clamped. The PNG is returned as is, the caller checks it.
    public static Model decode(byte[] compressed) throws IOException {
        if (compressed.length > MAX_COMPRESSED) throw new IOException("too big");
        ByteBuffer in = ByteBuffer.wrap(inflate(compressed)).order(ByteOrder.LITTLE_ENDIAN);
        try {
            byte[] magic = new byte[4];
            in.get(magic);
            if (!java.util.Arrays.equals(magic, MAGIC)) throw new IOException("not a carriage model");
            int width = Short.toUnsignedInt(in.getShort()), height = Short.toUnsignedInt(in.getShort());
            if (width < 1 || height < 1 || width > MAX_SHEET || height > MAX_SHEET) throw new IOException("bad sheet size");
            int pngLength = in.getInt();
            if (pngLength < 1 || pngLength > in.remaining()) throw new IOException("bad PNG length");
            byte[] png = new byte[pngLength];
            in.get(png);
            in.position(12 + pad(pngLength));
            int groupCount = in.getInt();
            if (groupCount < 0 || groupCount > MAX_GROUPS) throw new IOException("bad group count");
            int[] flags = new int[groupCount], quads = new int[groupCount];
            long total = 0;
            for (int i = 0; i < groupCount; i++) {
                flags[i] = in.getInt() & TRANSLUCENT;
                quads[i] = in.getInt();
                total += quads[i];
                if (quads[i] < 0 || total > MAX_QUADS) throw new IOException("too many quads");
            }
            List<Group> groups = new ArrayList<>(groupCount);
            for (int i = 0; i < groupCount; i++) {
                int vertices = quads[i] * 4;
                float[] positions = new float[vertices * 3], uvs = new float[vertices * 2];
                for (int j = 0; j < positions.length; j++) {
                    positions[j] = in.getFloat();
                    if (!(Math.abs(positions[j]) <= MAX_REACH)) throw new IOException("vertex out of reach");
                }
                for (int j = 0; j < uvs.length; j++) {
                    float uv = in.getFloat();
                    uvs[j] = Float.isFinite(uv) ? Math.max(0, Math.min(1, uv)) : 0;
                }
                byte[] colours = new byte[vertices * 4], light = new byte[vertices];
                in.get(colours).get(light);
                for (int j = 0; j < light.length; j++) light[j] = (byte) Math.min(15, Byte.toUnsignedInt(light[j]));
                groups.add(new Group(flags[i], positions, uvs, colours, light));
            }
            if (in.hasRemaining()) throw new IOException("trailing data");
            return new Model(width, height, png, groups);
        } catch (RuntimeException e) {
            //BufferUnderflowException and the like: cut off or lying about its sizes
            throw new IOException("malformed carriage model", e);
        }
    }

    private static byte[] inflate(byte[] compressed) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] data = in.readNBytes(MAX_RAW + 1);
            if (data.length > MAX_RAW) throw new IOException("too big unpacked");
            return data;
        }
    }

    private static int pad(int length) {
        return (length + 3) & ~3;
    }
}
