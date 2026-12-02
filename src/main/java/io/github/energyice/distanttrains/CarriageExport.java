package io.github.energyice.distanttrains;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import io.github.energyice.distanttrains.link.CarriageModelFormat;
import io.github.energyice.distanttrains.mixin.CompositeRenderTypeAccessor;
import io.github.energyice.distanttrains.mixin.CompositeStateAccessor;
import io.github.energyice.distanttrains.mixin.TextureStateAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.opengl.GL11;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

//A carriage baked exactly as the client draws it up close (block models, copycats, block entity renderers such as
// bogeys and doors), exported for the server's BlueMap overlay in CarriageModelFormat: the quads in the carriage's
// frame and the parts of the textures they use packed into one sheet. Render thread.
final class CarriageExport {
    //Textures that aren't atlases (entity textures of block entity renderers) are copied whole, up to this size
    private static final int MAX_TEXTURE = 1024;
    //Vanilla's world lighting for entities (Lighting.setupLevel and the shaders' minecraft_mix_light), which block
    // entity renderers rely on; block models come with their shading in their colours already
    private static final float[] LIGHT_0 = normalize(0.2f, 1, -0.7f), LIGHT_1 = normalize(-0.2f, 1, 0.7f);

    //A part of a texture copied into the sheet: an atlas sprite's first frame, or a whole texture
    private static final class Region {
        final NativeImage image;
        final int width, height;
        final boolean translucent;
        int x, y;

        Region(NativeImage image, int width, int height) {
            this.image = image;
            this.width = width;
            this.height = height;
            boolean partial = false;
            for (int y = 0; y < height && !partial; y++) {
                for (int x = 0; x < width && !partial; x++) {
                    int alpha = image.getPixelRGBA(x, y) >>> 24;
                    partial = alpha > 0 && alpha < 255;
                }
            }
            translucent = partial;
        }
    }

    //uv: 0..1 within the region
    private record Quad(float[] positions, float[] uv, byte[] colours, byte[] light, Region region, boolean translucent) {}

    private final CarriageCache.Parsed carriage;
    private final List<Quad> quads = new ArrayList<>();
    private final Map<Object, Region> regions = new LinkedHashMap<>();
    private final Map<TextureAtlas, SpriteLookup> lookups = new HashMap<>();
    private final List<NativeImage> downloaded = new ArrayList<>();
    private final Map<ResourceLocation, NativeImage> textures = new HashMap<>();

    private CarriageExport(CarriageCache.Parsed carriage) {
        this.carriage = carriage;
    }

    //The carriage in CarriageModelFormat, null if nothing of it could be exported
    static byte[] export(CarriageCache.Parsed carriage) throws IOException {
        var export = new CarriageExport(carriage);
        try {
            CarriageCache.record(carriage.level(), (layer, rendered) -> {
                try {
                    export.add(layer, rendered);
                } finally {
                    rendered.release();
                }
            });
            return export.encode();
        } finally {
            export.downloaded.forEach(NativeImage::close);
        }
    }

    private void add(RenderType layer, BufferBuilder.RenderedBuffer rendered) {
        var state = rendered.drawState();
        int corners = switch (state.mode()) {
            case QUADS -> 4;
            case TRIANGLES -> 3;
            default -> 0;
        };
        ResourceLocation textureName = texture(layer);
        if (corners == 0 || textureName == null) return;
        //Loads it if nothing drew with it yet (block entity renderers only bind their textures when drawn)
        AbstractTexture texture = Minecraft.getInstance().getTextureManager().getTexture(textureName);
        SpriteLookup sprites = texture instanceof TextureAtlas atlas ? lookups.computeIfAbsent(atlas, SpriteLookup::new) : null;

        VertexFormat format = state.format();
        int position = offset(format, DefaultVertexFormat.ELEMENT_POSITION), colour = offset(format, DefaultVertexFormat.ELEMENT_COLOR);
        int uv = offset(format, DefaultVertexFormat.ELEMENT_UV0), light = offset(format, DefaultVertexFormat.ELEMENT_UV2);
        int normal = offset(format, DefaultVertexFormat.ELEMENT_NORMAL);
        if (position < 0 || uv < 0) return;
        boolean shade = normal >= 0 && !format.equals(DefaultVertexFormat.BLOCK);
        ByteBuffer buffer = rendered.vertexBuffer().order(ByteOrder.nativeOrder());
        int base = buffer.position(), stride = format.getVertexSize();
        int fx = carriage.forward().getStepX(), fz = carriage.forward().getStepZ();
        var origin = carriage.origin();

        for (int first = 0; first + corners <= state.vertexCount(); first += corners) {
            float[] positions = new float[12], uvs = new float[8];
            byte[] colours = new byte[16], lights = new byte[4];
            float centreU = 0, centreV = 0;
            boolean translucent = false;
            for (int corner = 0; corner < 4; corner++) {
                //Triangles become quads with the last corner twice
                int at = base + (first + Math.min(corner, corners - 1)) * stride;
                double x = buffer.getFloat(at + position) - origin.x, y = buffer.getFloat(at + position + 4) - origin.y;
                double z = buffer.getFloat(at + position + 8) - origin.z;
                positions[corner * 3] = (float) (fx * x + fz * z);
                positions[corner * 3 + 1] = (float) y;
                positions[corner * 3 + 2] = (float) (-fz * x + fx * z);
                uvs[corner * 2] = buffer.getFloat(at + uv);
                uvs[corner * 2 + 1] = buffer.getFloat(at + uv + 4);
                centreU += uvs[corner * 2] / 4;
                centreV += uvs[corner * 2 + 1] / 4;
                float factor = shade ? entityLight(buffer.get(at + normal), buffer.get(at + normal + 1), buffer.get(at + normal + 2)) : 1;
                for (int c = 0; c < 4; c++) {
                    int value = colour < 0 ? 255 : Byte.toUnsignedInt(buffer.get(at + colour + c));
                    colours[corner * 4 + c] = (byte) (c < 3 ? Math.round(value * factor) : value);
                }
                translucent |= colours[corner * 4 + 3] != (byte) 255;
                //Block light, in the lightmap coordinate's first short as 16 per level
                lights[corner] = (byte) (light < 0 ? 0 : Math.min(15, Short.toUnsignedInt(buffer.getShort(at + light)) >> 4));
            }

            Region region;
            if (sprites != null) {
                TextureAtlasSprite sprite = sprites.find(centreU, centreV);
                if (sprite == null) continue;
                region = regions.computeIfAbsent(sprite, s -> new Region(sprite.contents().getOriginalImage(),
                        sprite.contents().width(), sprite.contents().height()));
                for (int corner = 0; corner < 4; corner++) {
                    uvs[corner * 2] = (uvs[corner * 2] - sprite.getU0()) / (sprite.getU1() - sprite.getU0());
                    uvs[corner * 2 + 1] = (uvs[corner * 2 + 1] - sprite.getV0()) / (sprite.getV1() - sprite.getV0());
                }
            } else {
                NativeImage image = textures.computeIfAbsent(textureName, name -> download(texture));
                if (image == null) continue;
                region = regions.computeIfAbsent(textureName, name -> new Region(image, image.getWidth(), image.getHeight()));
            }
            quads.add(new Quad(positions, uvs, colours, lights, region, translucent || region.translucent));
        }
    }

    private byte[] encode() throws IOException {
        if (quads.isEmpty() || quads.size() > CarriageModelFormat.MAX_QUADS) return null;
        int[] size = pack();
        if (size == null) return null;
        int width = size[0], height = size[1];
        byte[] png;
        try (NativeImage sheet = new NativeImage(width, height, true)) {
            for (Region region : regions.values()) {
                //One pixel of each edge repeated around it, so sampling at an edge never picks up a neighbour
                for (int y = -1; y <= region.height; y++) {
                    for (int x = -1; x <= region.width; x++) {
                        int pixel = region.image.getPixelRGBA(Math.max(0, Math.min(region.width - 1, x)), Math.max(0, Math.min(region.height - 1, y)));
                        sheet.setPixelRGBA(region.x + 1 + x, region.y + 1 + y, pixel);
                    }
                }
            }
            png = sheet.asByteArray();
        }
        List<CarriageModelFormat.Group> groups = new ArrayList<>();
        for (boolean translucent : new boolean[]{false, true}) {
            List<Quad> part = quads.stream().filter(quad -> quad.translucent() == translucent).toList();
            if (part.isEmpty()) continue;
            int n = part.size();
            float[] positions = new float[n * 12], uvs = new float[n * 8];
            byte[] colours = new byte[n * 16], light = new byte[n * 4];
            for (int i = 0; i < n; i++) {
                Quad quad = part.get(i);
                Region region = quad.region();
                System.arraycopy(quad.positions(), 0, positions, i * 12, 12);
                for (int corner = 0; corner < 4; corner++) {
                    float u = Math.max(0, Math.min(1, quad.uv()[corner * 2])), v = Math.max(0, Math.min(1, quad.uv()[corner * 2 + 1]));
                    uvs[i * 8 + corner * 2] = (region.x + 1 + u * region.width) / width;
                    uvs[i * 8 + corner * 2 + 1] = (region.y + 1 + v * region.height) / height;
                }
                System.arraycopy(quad.colours(), 0, colours, i * 16, 16);
                System.arraycopy(quad.light(), 0, light, i * 4, 4);
            }
            groups.add(new CarriageModelFormat.Group(translucent ? CarriageModelFormat.TRANSLUCENT : 0, positions, uvs, colours, light));
        }
        return CarriageModelFormat.encode(new CarriageModelFormat.Model(width, height, png, groups));
    }

    //Shelf packing, tallest first, each region with a pixel of border: the narrowest power of two width it fits
    // into about square. Width and height of the sheet, null if it won't fit at all.
    private int[] pack() {
        List<Region> sorted = new ArrayList<>(regions.values());
        sorted.sort(Comparator.comparingInt((Region region) -> region.height).reversed());
        for (int width = 64; width <= CarriageModelFormat.MAX_SHEET; width *= 2) {
            int x = 0, y = 0, shelf = 0;
            boolean fits = true;
            for (Region region : sorted) {
                int w = region.width + 2, h = region.height + 2;
                if (w > width) {
                    fits = false;
                    break;
                }
                if (x + w > width) {
                    x = 0;
                    y += shelf;
                    shelf = 0;
                }
                region.x = x;
                region.y = y;
                x += w;
                shelf = Math.max(shelf, h);
            }
            int height = y + shelf;
            if (fits && (height <= width || width == CarriageModelFormat.MAX_SHEET) && height <= CarriageModelFormat.MAX_SHEET) {
                return new int[]{width, Math.max(1, height)};
            }
        }
        return null;
    }

    //The texture a render type draws with, null for none, several, or a kind of render type we can't look into
    private static ResourceLocation texture(RenderType layer) {
        if (!(layer instanceof CompositeRenderTypeAccessor composite)) return null;
        var textureState = ((CompositeStateAccessor) (Object) composite.distanttrains$state()).distanttrains$textureState();
        return ((TextureStateAccessor) textureState).distanttrains$texture().orElse(null);
    }

    //A texture's pixels from the graphics card, for textures that keep no copy (entity textures)
    private NativeImage download(AbstractTexture texture) {
        RenderSystem.bindTexture(texture.getId());
        int width = GlStateManager._getTexLevelParameter(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
        int height = GlStateManager._getTexLevelParameter(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
        if (width < 1 || height < 1 || width > MAX_TEXTURE || height > MAX_TEXTURE) return null;
        NativeImage image = new NativeImage(width, height, false);
        image.downloadTexture(0, false);
        downloaded.add(image);
        return image;
    }

    private static int offset(VertexFormat format, VertexFormatElement element) {
        int index = format.getElements().indexOf(element);
        return index < 0 ? -1 : format.getOffset(index);
    }

    private static float entityLight(byte nx, byte ny, byte nz) {
        float[] n = normalize(nx, ny, nz);
        float light = Math.max(0, dot(LIGHT_0, n)) + Math.max(0, dot(LIGHT_1, n));
        return Math.min(1, light * 0.6f + 0.4f);
    }

    private static float[] normalize(float x, float y, float z) {
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        return length == 0 ? new float[]{0, 1, 0} : new float[]{x / length, y / length, z / length};
    }

    private static float dot(float[] a, float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    //Which sprite of an atlas a texture coordinate falls on: the sprites sorted into a grid over the atlas
    private static final class SpriteLookup {
        private static final int CELLS = 64;
        private final List<List<TextureAtlasSprite>> cells = new ArrayList<>(CELLS * CELLS);

        SpriteLookup(TextureAtlas atlas) {
            for (int i = 0; i < CELLS * CELLS; i++) cells.add(new ArrayList<>());
            for (ResourceLocation name : atlas.getTextureLocations()) {
                TextureAtlasSprite sprite = atlas.getSprite(name);
                int x0 = cell(sprite.getU0()), x1 = cell(sprite.getU1()), y0 = cell(sprite.getV0()), y1 = cell(sprite.getV1());
                for (int y = y0; y <= y1; y++) for (int x = x0; x <= x1; x++) cells.get(y * CELLS + x).add(sprite);
            }
        }

        TextureAtlasSprite find(float u, float v) {
            for (TextureAtlasSprite sprite : cells.get(cell(v) * CELLS + cell(u))) {
                if (u >= sprite.getU0() && u <= sprite.getU1() && v >= sprite.getV0() && v <= sprite.getV1()) return sprite;
            }
            return null;
        }

        private static int cell(float coordinate) {
            return Math.max(0, Math.min(CELLS - 1, (int) (coordinate * CELLS)));
        }
    }
}
