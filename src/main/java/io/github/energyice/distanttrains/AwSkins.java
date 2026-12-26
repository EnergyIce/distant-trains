package io.github.energyice.distanttrains;

import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.logging.LogUtils;
import moe.plushie.armourers_workshop.api.client.IRenderType;
import moe.plushie.armourers_workshop.compat.client.renderer.vertex.AbstractVertexConsumer;
import moe.plushie.armourers_workshop.core.armature.Armatures;
import moe.plushie.armourers_workshop.core.blockentity.SkinnableBlockEntity;
import moe.plushie.armourers_workshop.core.client.bake.BakedArmature;
import moe.plushie.armourers_workshop.core.client.bake.BakedSkin;
import moe.plushie.armourers_workshop.core.client.bake.BakedSkinPart;
import moe.plushie.armourers_workshop.core.client.bake.SkinBakery;
import moe.plushie.armourers_workshop.core.client.other.SkinRenderType;
import moe.plushie.armourers_workshop.core.client.render.state.MannequinRenderState;
import moe.plushie.armourers_workshop.core.client.texture.SmartTexture;
import moe.plushie.armourers_workshop.core.data.ticket.TicketManager;
import moe.plushie.armourers_workshop.core.math.OpenPoseStack;
import moe.plushie.armourers_workshop.core.skin.texture.SkinPaintScheme;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

//Armourer's Workshop skins of carriage blocks. AW draws them through a render pipeline of its own, which can't be
// recorded, so their faces are read from its baked skins here. Only used through Aw. Render thread.
// Animated skins stand still.
final class AwSkins {
    private static final Logger LOGGER = LogUtils.getLogger();
    //A skin the server doesn't send within this is left out
    private static final long GIVE_UP_MILLIS = 30_000;
    private static final Map<String, Long> requested = new HashMap<>();
    private static final Set<String> failed = ConcurrentHashMap.newKeySet();
    private static final Set<SmartTexture> retained = new HashSet<>();
    private static final Map<ResourceLocation, NativeImage> images = new HashMap<>();
    private static final Set<String> logged = new HashSet<>();
    //Skins no longer waited for, and those of them that came after all
    private static final Set<String> gaveUp = ConcurrentHashMap.newKeySet(), late = ConcurrentHashMap.newKeySet();
    //Skins that came, and those asked for again because AW had dropped them before they were read: it only keeps a skin
    // for 30 seconds without use
    private static final Set<String> loaded = ConcurrentHashMap.newKeySet();
    private static final Set<String> askedAgain = new HashSet<>();

    private AwSkins() {}

    //Whether all skins of a stored carriage are there to be read. Asks for the missing ones.
    //A carriage waiting to be built is asked about every frame, going through all its block entities each time cost
    // frames. By identity (weak keys), hashing a carriage's data would cost as much.
    private static final Map<CompoundTag, Set<String>> skins = new MapMaker().weakKeys().makeMap();

    private static Set<String> skins(CompoundTag carriage) {
        Set<String> ids = new HashSet<>();
        ListTag entities = carriage.getList("entities", Tag.TAG_COMPOUND);
        for (int i = 0; i < entities.size(); i++) {
            String id = entities.getCompound(i).getCompound("data").getCompound("Skin").getString("Identifier");
            if (!id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    static boolean ready(CompoundTag carriage) {
        boolean ready = true;
            for (String id : skins.computeIfAbsent(carriage, AwSkins::skins)) {
                if (failed.contains(id)) continue;
                if (SkinBakery.getInstance().getSkin(id) != null) {
                    requested.remove(id);
                    askedAgain.remove(id);
                    continue;
                }
                Long since = requested.get(id);
                if (since != null && Util.getMillis() - since >= GIVE_UP_MILLIS && loaded.contains(id) && askedAgain.add(id)) since = null;
                if (since == null) {
                    requested.put(id, Util.getMillis());
                    loaded.remove(id);
                    SkinBakery.getInstance().loadSkin(TicketManager.RENDERER.get(id), (skin, error) -> {
                        if (skin == null) {
                            failed.add(id);
                            return;
                        }
                        loaded.add(id);
                        //Only this once: it's loaded again every time a carriage with it is built
                        if (gaveUp.remove(id)) late.add(id);
                    });
                    ready = false;
                } else if (Util.getMillis() - since < GIVE_UP_MILLIS) {
                    ready = false;
                } else {
                    gaveUp.add(id);
                }
            }
        return ready;
    }

    //The faces of the skin this block entity shows, in the carriage's block coordinates. Only the block a skin is
    // placed with draws it, like in the game.
    static void faces(BlockEntity blockEntity, BlockPos pos, Consumer<Aw.Face> output) {
            if (!(blockEntity instanceof SkinnableBlockEntity skinnable) || !skinnable.isParent()) return;
            var descriptor = skinnable.getSkin();
            BakedSkin skin = SkinBakery.getInstance().getSkin(descriptor.identifier());
            if (skin == null) return;
            var pose = new OpenPoseStack();
            pose.translate(pos.getX() + 0.5f, pos.getY() + 0.5f, pos.getZ() + 0.5f);
            skinnable.getRenderRotations(blockEntity.getBlockState()).ifPresent(pose::rotate);
            pose.scale(-0.0625f, -0.0625f, 0.0625f);
            var scheme = skin.resolve(MannequinRenderState.getPlaceholder(), descriptor.paintScheme());
            long start = System.nanoTime();
            var armature = new BakedArmature(Armatures.ANY);
            List<Aw.Face> faces = new ArrayList<>();
            for (BakedSkinPart part : skin.parts()) {
                var joint = armature.transformByPart(part);
                if (joint == null) continue;
                pose.pushPose();
                joint.apply(pose);
                part(part, scheme, pose, faces);
                pose.popPose();
            }
            if (DistantTrains.IS_DEV_BUILD && logged.add(descriptor.identifier())) {
                LOGGER.info("Skin {}: {} faces in {} ms, textures {}", descriptor.identifier(), faces.size(),
                        (System.nanoTime() - start) / 1_000_000.0, faces.stream().map(Aw.Face::texture).distinct().toList());
            }
            faces.forEach(output);
    }

    private static void part(BakedSkinPart part, SkinPaintScheme scheme, OpenPoseStack pose, List<Aw.Face> output) {
        pose.pushPose();
        part.transform().apply(pose);
        part.quads().forEach((renderType, list) -> {
            ResourceLocation texture = texture(renderType);
            if (texture == null) {
                if (logged.add(renderType.name())) LOGGER.warn("Skin render type without a texture left out: {}", renderType.name());
                return;
            }
            list.forEach((transform, faces) -> {
                pose.pushPose();
                transform.apply(pose);
                var collector = new Collector();
                var consumer = AbstractVertexConsumer.wrap(collector);
                for (var face : faces) {
                    collector.size = 0;
                    face.render(part, scheme, 0xF000F0, 0, pose, consumer);
                    int stride = Aw.Face.STRIDE;
                    //Cube faces are quads, mesh faces one or two triangles
                    int corners = collector.size == 4 * stride ? 4 : 3;
                    for (int at = 0; at + corners * stride <= collector.size; at += corners * stride) {
                        float[] vertices = new float[corners * stride];
                        System.arraycopy(collector.data, at, vertices, 0, vertices.length);
                        output.add(new Aw.Face(texture, renderType.isTranslucent(), renderType.isEmissive(), vertices));
                    }
                }
                pose.popPose();
            });
        });
        for (BakedSkinPart child : part.children()) part(child, scheme, pose, output);
        pose.popPose();
    }

    //Skins with textures of their own keep them only while someone holds on to them
    private static ResourceLocation texture(IRenderType renderType) {
        SmartTexture smart = SmartTexture.of(renderType);
        if (smart != null) {
            if (retained.add(smart)) smart.retain();
            return ResourceLocation.tryParse(smart.location().toString());
        }
        try {
            Field field = SkinRenderType.class.getDeclaredField("texture");
            field.setAccessible(true);
            Object key = field.get(renderType);
            return key == null ? null : ResourceLocation.tryParse(key.toString());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    //Its texture there times its vertex colour
    static int colour(Aw.Face face, float u, float v) {
        NativeImage image = images.computeIfAbsent(face.texture(), name -> {
            var texture = Minecraft.getInstance().getTextureManager().getTexture(name);
            RenderSystem.bindTexture(texture.getId());
            int width = GlStateManager._getTexLevelParameter(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
            int height = GlStateManager._getTexLevelParameter(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            var copy = new NativeImage(Math.max(1, width), Math.max(1, height), false);
            copy.downloadTexture(0, false);
            return copy;
        });
        float[] f = face.vertices();
        //ABGR
        int pixel = image.getPixelRGBA(Math.floorMod((int) (u * image.getWidth()), image.getWidth()),
                Math.floorMod((int) (v * image.getHeight()), image.getHeight()));
        if ((pixel >>> 24) * f[11] < 128 * 255) return -1;
        int red = (int) ((pixel & 255) * f[8] / 255), green = (int) (((pixel >> 8) & 255) * f[9] / 255);
        int blue = (int) (((pixel >> 16) & 255) * f[10] / 255);
        return red << 16 | green << 8 | blue;
    }

    static Set<String> missing(CompoundTag carriage) {
        Set<String> missing = new HashSet<>(skins.computeIfAbsent(carriage, AwSkins::skins));
        missing.retainAll(gaveUp);
        return missing;
    }

    static Set<String> arrivedLate() {
        if (late.isEmpty()) return Set.of();
        Set<String> arrived = Set.copyOf(late);
        late.removeAll(arrived);
        return arrived;
    }

    //On leaving a world
    static void clear() {
        requested.clear();
        failed.clear();
        gaveUp.clear();
        late.clear();
        loaded.clear();
        askedAgain.clear();
        //The render thread's, carriage models closed before this still point at the textures
        RenderSystem.recordRenderCall(() -> {
            retained.forEach(SmartTexture::release);
            retained.clear();
            images.values().forEach(NativeImage::close);
            images.clear();
        });
    }

    //What one face writes
    private static final class Collector implements VertexConsumer {
        float[] data = new float[6 * Aw.Face.STRIDE];
        int size;
        private final float[] vertex = new float[Aw.Face.STRIDE];

        @Override
        public VertexConsumer vertex(double x, double y, double z) {
            vertex[0] = (float) x;
            vertex[1] = (float) y;
            vertex[2] = (float) z;
            return this;
        }

        @Override
        public VertexConsumer color(int r, int g, int b, int a) {
            vertex[8] = r;
            vertex[9] = g;
            vertex[10] = b;
            vertex[11] = a;
            return this;
        }

        @Override
        public VertexConsumer uv(float u, float v) {
            vertex[3] = u;
            vertex[4] = v;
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
            vertex[5] = x;
            vertex[6] = y;
            vertex[7] = z;
            return this;
        }

        @Override
        public void endVertex() {
            if (size + Aw.Face.STRIDE > data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
            System.arraycopy(vertex, 0, data, size, Aw.Face.STRIDE);
            size += Aw.Face.STRIDE;
        }

        @Override
        public void defaultColor(int r, int g, int b, int a) {}

        @Override
        public void unsetDefaultColor() {}
    }
}
