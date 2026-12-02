package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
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

    //What Voxy renders this frame. fogColour: rgb 0..1. fog false: Voxy's environmental fog is off.
    record View(double range, boolean fog, float fogStart, float fogEnd, float[] fogColour, float fogIntensity, float fogDensity) {}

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
    static View view() {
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
                return new View(range, false, 0, 0, null, 0, 0);
            }
            View view = new View(renderDistance.getFloat(voxyConfig) * BLOCKS_PER_RENDER_DISTANCE,
                    environmentalFog.getBoolean(voxyConfig),
                    (float) fogStart.invoke(system), (float) fogEnd.invoke(system), (float[]) fogColour.invoke(system),
                    fogIntensity.getFloat(voxyConfig), fogDensity.getFloat(voxyConfig));
            report("LOD range " + Math.round(view.range()) + ", fog " + (view.fog() ? "on" : "off") + " from "
                    + Math.round(view.fogStart()) + " to " + Math.round(view.fogEnd()) + ", intensity "
                    + view.fogIntensity() + ", density " + view.fogDensity());
            return view;
        } catch (ReflectiveOperationException | RuntimeException e) {
            disable(e);
            return null;
        }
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
