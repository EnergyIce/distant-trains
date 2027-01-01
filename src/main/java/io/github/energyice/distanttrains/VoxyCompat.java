package io.github.energyice.distanttrains;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraftforge.fml.ModList;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;

//Optional Voxy support, through reflection so this jar contains no Voxy code and doesn't need Voxy at all.
// Voxy switches vanilla fog off and fogs its LODs itself, from the vanilla fog start out to its LOD render distance.
// Distant trains have to follow that same fog and end where the LODs end.
final class VoxyCompat {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final double BLOCKS_PER_RENDER_DISTANCE = 32 * 16;
    //Voxy's far plane (VoxyRenderSystem.computeProjectionMat)
    private static final float FAR = 16 * 3000;

    private static boolean available = ModList.get().isLoaded("voxy");
    private static Field config, renderDistance, fogIntensity, fogDensity, environmentalFog, subdivision,
            pipeline, framebuffer, textureId, viewProjection;
    private static Method renderingEnabled, renderSystem, fogStart, fogEnd, fogColour, engine,
            renderProperties, zeroToOneDepth, depthTexture, viewport, holdWorld, releaseWorld, acquireSection, releaseSection, sectionChildren,
            sectionVoxels;

    static {
        if (available) {
            try {
                ClassLoader loader = VoxyCompat.class.getClassLoader();
                Class<?> configClass = Class.forName("me.cortex.voxy.client.config.VoxyConfig", false, loader);
                config = configClass.getField("CONFIG");
                renderDistance = configClass.getField("sectionRenderDistance");
                fogIntensity = configClass.getField("fogIntensity");
                fogDensity = configClass.getField("fogDensity");
                environmentalFog = configClass.getField("useEnvironmentalFog");
                subdivision = configClass.getField("subDivisionSize");
                renderingEnabled = configClass.getMethod("isRenderingEnabled");
                renderSystem = Class.forName("me.cortex.voxy.client.core.IGetVoxyRenderSystem", false, loader).getMethod("getNullable");
                Class<?> renderSystemClass = Class.forName("me.cortex.voxy.client.core.VoxyRenderSystem", false, loader);
                fogStart = renderSystemClass.getMethod("getCapturedFogStart");
                fogEnd = renderSystemClass.getMethod("getCapturedFogEnd");
                fogColour = renderSystemClass.getMethod("getCapturedFogColor");
                engine = renderSystemClass.getMethod("getEngine");
                Class<?> propertiesClass = Class.forName("me.cortex.voxy.client.core.RenderProperties", false, loader);
                renderProperties = propertiesClass.getMethod("getRenderProperties");
                zeroToOneDepth = propertiesClass.getMethod("isZero2One");
                pipeline = renderSystemClass.getDeclaredField("pipeline");
                pipeline.setAccessible(true);
                framebuffer = pipeline.getType().getField("fb");
                depthTexture = framebuffer.getType().getMethod("getDepthTex");
                textureId = depthTexture.getReturnType().getField("id");
                viewport = renderSystemClass.getMethod("getViewport");
                viewProjection = viewport.getReturnType().getField("MVP");
                Class<?> engineClass = Class.forName("me.cortex.voxy.common.world.WorldEngine", false, loader);
                holdWorld = engineClass.getMethod("acquireRef");
                releaseWorld = engineClass.getMethod("releaseRef");
                acquireSection = engineClass.getMethod("acquireIfExists", int.class, int.class, int.class, int.class);
                Class<?> sectionClass = Class.forName("me.cortex.voxy.common.world.WorldSection", false, loader);
                releaseSection = sectionClass.getMethod("release");
                sectionChildren = sectionClass.getMethod("getNonEmptyChildren");
                sectionVoxels = sectionClass.getMethod("_unsafeGetRawDataArray");
            } catch (ReflectiveOperationException | LinkageError e) {
                disable(e);
            }
        }
    }

    private VoxyCompat() {}

    //null when Voxy isn't installed, has rendering turned off, is still starting, or isn't a version this adapter knows
    static DistantTrainRenderer.Lod view() {
        if (!available) return null;
        try {
            Object voxyConfig = config.get(null);
            if (voxyConfig == null || !(boolean) renderingEnabled.invoke(voxyConfig)) {
                report("not rendering (config " + (voxyConfig != null) + ")");
                return null;
            }
            Object system = renderSystem.invoke(null);
            if (system == null) {
                report("starting, no LOD terrain yet");
                return null;
            }
            double range = renderDistance.getFloat(voxyConfig) * BLOCKS_PER_RENDER_DISTANCE;
            boolean fogOn = environmentalFog.getBoolean(voxyConfig);
            float start = (float) fogStart.invoke(system), end = (float) fogEnd.invoke(system);
            if ((boolean) zeroToOneDepth.invoke(renderProperties.invoke(null))) {
                start = shownAt(start);
                end = shownAt(end);
            }
            float intensity = fogIntensity.getFloat(voxyConfig), density = fogDensity.getFloat(voxyConfig);
            report("LOD range " + Math.round(range) + ", fog " + (fogOn ? "on" : "off") + " from " + Math.round(start)
                    + " to " + Math.round(end) + ", intensity " + intensity + ", density " + density);
            boolean fog = fogOn && Math.abs(end - start) > 1;
            return new DistantTrainRenderer.Lod(range,
                    fog ? fog(start, end, (float[]) fogColour.invoke(system), intensity, density) : null,
                    new Terrain(engine.invoke(system)), depth(system), false, subdivision.getFloat(voxyConfig) / 64);
        } catch (ReflectiveOperationException | RuntimeException e) {
            disable(e);
            return null;
        }
    }

    //Voxy's terrain depth this frame, null before it has drawn any. OpenGL's usual -1..1, whatever Voxy makes of it.
    private static TrainDepth.Source depth(Object system) throws ReflectiveOperationException {
        Object view = viewport.invoke(system), texture = depthTexture.invoke(framebuffer.get(pipeline.get(system)));
        if (view == null || texture == null) return null;
        return new TrainDepth.Source(textureId.getInt(texture), new Matrix4d((Matrix4f) viewProjection.get(view)).invert(), false);
    }

    //The distance at which Voxy's terrain really has the fog meant for a distance. Voxy works out how far away terrain
    // is from its depth buffer, as if OpenGL's depth range were set to 0..1, which it never does. So it takes terrain
    // for up to twice as far away as it is: 1/seen = (1/real + 1/FAR) / 2. With a fog end of 8256 blocks, terrain is
    // gone at 4516, and trains beyond stood out as dark specks.
    // shortcut: in between start and end this is off by up to 3% fog, do it per distance if trains ever stand out.
    private static float shownAt(float distance) {
        return FAR * distance / (2 * FAR - distance);
    }

    //Voxy keeps its terrain in sections of 32 blocks and mip levels of them, level 2 covers 128. Each section knows
    // which of its 8 halves have anything in them: those are the 64 block cells. Child bits: 1 x, 2 z, 4 y.
    // world: Voxy's engine for the level it renders.
    private record Terrain(Object world) implements LodTerrain.Source {
        private static final int LEVEL = 2, SECTION_BITS = LodTerrain.CELL_BITS + 1;

        @Override
        public Callable<Boolean> lookup(int x, int z) throws ReflectiveOperationException {
            var level = Minecraft.getInstance().level;
            int bottom = level.getMinBuildHeight() >> SECTION_BITS, top = (level.getMaxBuildHeight() - 1) >> SECTION_BITS;
            int column = (x >> LodTerrain.CELL_BITS & 1) | (z >> LodTerrain.CELL_BITS & 1) << 1;
            int cell = 1 << column | 1 << (column | 4);
            //Voxy doesn't close a world that is held. Held from here on, not from when the lookup runs: now, with its
            // renderer up, the world is open for sure
            holdWorld.invoke(world);
            return () -> {
                try {
                    for (int y = bottom; y <= top; y++) {
                        Object section = acquireSection.invoke(world, LEVEL, x >> SECTION_BITS, y, z >> SECTION_BITS);
                        if (section == null) continue;
                        int children = (byte) sectionChildren.invoke(section);
                        releaseSection.invoke(section);
                        if ((children & cell) != 0) return true;
                    }
                    return false;
                } finally {
                    releaseWorld.invoke(world);
                }
            };
        }

        //Level 0 has every block, 32 to a section's side. A voxel's top byte is its light, air is nothing but light.
        @Override
        public Callable<byte[]> light(int sectionX, int sectionY, int sectionZ) throws ReflectiveOperationException {
            holdWorld.invoke(world);
            return () -> {
                try {
                    Object section = acquireSection.invoke(world, 0, sectionX >> 1, sectionY >> 1, sectionZ >> 1);
                    if (section == null) return null;
                    try {
                        long[] voxels = (long[]) sectionVoxels.invoke(section);
                        int corner = (sectionY & 1) << 14 | (sectionZ & 1) << 9 | (sectionX & 1) << 4;
                        byte[] light = new byte[4096];
                        long any = 0;
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                for (int x = 0; x < 16; x++) {
                                    long voxel = voxels[corner + (y << 10 | z << 5 | x)];
                                    any |= voxel;
                                    light[LodTerrain.lightIndex(x, y, z)] = (byte) (voxel >>> 56);
                                }
                            }
                        }
                        //Only air without any light: the game had no light for it when Voxy stored it, up in the air
                        return any == 0 ? null : light;
                    } finally {
                        releaseSection.invoke(section);
                    }
                } finally {
                    releaseWorld.invoke(world);
                }
            };
        }
    }

    //Voxy's LOD fog (post/blit_texture_depth_cutout.frag): smoothstep, bent by density, scaled by intensity. With
    // density 0 and intensity 1 it is the game's own.
    static DistantTrainRenderer.Fog fog(float start, float end, float[] colour, float intensity, float density) {
        var shape = RenderSystem.getShaderFogShape() == FogShape.CYLINDER
                ? DistantTrainRenderer.Fog.Shape.CYLINDER : DistantTrainRenderer.Fog.Shape.SPHERE;
        return new DistantTrainRenderer.Fog(start, end, colour, shape, t -> {
            t = Mth.clamp(t, 0, 1);
            t = t * t * (3 - 2 * t);
            if (density > 0) t = (Math.exp(density * t) - 1) / (Math.exp(density) - 1);
            return t * intensity;
        });
    }

    //What the adapter sees, logged whenever it changes, so a mismatch with Voxy's terrain can be traced in latest.log
    private static String reported;

    private static void report(String state) {
        if (state.equals(reported)) return;
        reported = state;
        LOGGER.info("Voxy: {}", state);
    }

    //Once, instead of failing every frame
    private static void disable(Throwable e) {
        available = false;
        LOGGER.warn("Voxy support disabled, this Voxy version isn't supported: {}", e.toString());
    }
}
