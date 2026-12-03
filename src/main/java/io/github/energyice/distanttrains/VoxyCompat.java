package io.github.energyice.distanttrains;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraftforge.fml.ModList;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

//Optional Voxy support, through reflection so this jar contains no Voxy code and doesn't need Voxy at all.
// Voxy switches vanilla fog off and fogs its LODs itself, from the vanilla fog start out to its LOD render distance.
// Distant trains have to follow that same fog and end where the LODs end.
final class VoxyCompat {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final double BLOCKS_PER_RENDER_DISTANCE = 32 * 16;

    private static boolean available = ModList.get().isLoaded("voxy");
    private static Field config, renderDistance, fogIntensity, fogDensity, environmentalFog;
    private static Method renderingEnabled, renderSystem, fogStart, fogEnd, fogColour;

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
                renderingEnabled = configClass.getMethod("isRenderingEnabled");
                renderSystem = Class.forName("me.cortex.voxy.client.core.IGetVoxyRenderSystem", false, loader).getMethod("getNullable");
                Class<?> renderSystemClass = Class.forName("me.cortex.voxy.client.core.VoxyRenderSystem", false, loader);
                fogStart = renderSystemClass.getMethod("getCapturedFogStart");
                fogEnd = renderSystemClass.getMethod("getCapturedFogEnd");
                fogColour = renderSystemClass.getMethod("getCapturedFogColor");
            } catch (ReflectiveOperationException | LinkageError e) {
                disable(e);
            }
        }
    }

    private VoxyCompat() {}

    //null when Voxy isn't installed, has rendering turned off, or isn't a version this adapter knows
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
                //Still starting up, no LOD terrain yet: trains only where the game itself draws terrain, instead of
                // all over an empty horizon while Voxy needs every frame it can get
                report("starting, trains limited to the render distance");
                double range = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16;
                return new DistantTrainRenderer.Lod(range, null);
            }
            double range = renderDistance.getFloat(voxyConfig) * BLOCKS_PER_RENDER_DISTANCE;
            boolean fogOn = environmentalFog.getBoolean(voxyConfig);
            float start = (float) fogStart.invoke(system), end = (float) fogEnd.invoke(system);
            float intensity = fogIntensity.getFloat(voxyConfig), density = fogDensity.getFloat(voxyConfig);
            report("LOD range " + Math.round(range) + ", fog " + (fogOn ? "on" : "off") + " from " + Math.round(start)
                    + " to " + Math.round(end) + ", intensity " + intensity + ", density " + density);
            boolean fog = fogOn && Math.abs(end - start) > 1;
            return new DistantTrainRenderer.Lod(range, fog ? fog(start, end, (float[]) fogColour.invoke(system), intensity, density) : null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            disable(e);
            return null;
        }
    }

    //Voxy's LOD fog (post/blit_texture_depth_cutout.frag): smoothstep, bent by density, scaled by intensity
    private static DistantTrainRenderer.Fog fog(float start, float end, float[] colour, float intensity, float density) {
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
