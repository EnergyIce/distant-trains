package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthRange;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiHeightFogMixMode;
import com.seibel.distanthorizons.api.methods.events.DhApiEventRegister;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeApplyShaderRenderEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeFogRenderEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiCancelableEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiFogRenderParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.objects.math.DhApiMat4f;
import net.minecraft.client.Minecraft;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.concurrent.Callable;

//Optional Distant Horizons support through its public API. Only touched once DistantTrains has seen DH installed,
// its classes don't exist otherwise.
// DH draws its LOD terrain into a framebuffer of its own and only copies the colour over, so the game's depth buffer
// knows nothing of it and distant trains would show through LOD hills. Its depth is handed to TrainDepth. Its fog and range are read from the same frame's render events.
final class DistantHorizonsCompat {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static boolean available = true;
    //This frame's, from DH's render events, cleared at the start of every frame: null when DH drew nothing
    private static Matrix4f inverseDhViewProjection;
    private static DhApiFogRenderParam fog;
    private static IDhApiLevelWrapper level;

    private DistantHorizonsCompat() {}

    static void register() {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent event) -> {
            if (event.phase != TickEvent.Phase.START) return;
            inverseDhViewProjection = null;
            fog = null;
            level = null;
        });
        try {
            DhApiEventRegister.on(DhApiBeforeApplyShaderRenderEvent.class, new DhApiBeforeApplyShaderRenderEvent() {
                @Override
                public void beforeRender(DhApiCancelableEventParam<DhApiRenderParam> event) {
                    capture(event.value);
                }
            });
            DhApiEventRegister.on(DhApiBeforeFogRenderEvent.class, new DhApiBeforeFogRenderEvent() {
                @Override
                public void beforeRender(DhApiCancelableEventParam<DhApiBeforeFogRenderEvent.EventParam> event) {
                    capture(event.value.getRenderParam());
                    //A copy: DH may reuse its object for the next frame
                    fog = event.value.getFogRenderParam().copy();
                }
            });
        } catch (LinkageError e) {
            disable(e);
        }
    }

    //DH's matrices are copied right away, the parameter object is reused
    private static void capture(DhApiRenderParam param) {
        if (param == null) return;
        inverseDhViewProjection = joml(param.dhInverseMvmProjectionMatrix);
        level = param.clientLevelWrapper;
    }

    //What DH renders this frame, null when it drew nothing, has rendering off, or isn't a version this adapter knows
    static DistantTrainRenderer.Lod view() {
        if (!available || level == null) return null;
        try {
            var configs = DhApi.Delayed.configs;
            if (configs == null || !configs.graphics().renderingEnabled().getValue()) return null;
            double range = configs.graphics().chunkRenderDistance().getValue() * 16.0;
            return new DistantTrainRenderer.Lod(range, fog == null ? null : fog(fog, range),
                    new Terrain(Minecraft.getInstance().level, level), depth(), true, 1);
        } catch (RuntimeException | LinkageError e) {
            disable(e);
            return null;
        }
    }

    //world: the game's, DH may wrap the same one again
    private record Terrain(Object world, IDhApiLevelWrapper level) implements LodTerrain.Source {
        @Override
        public Callable<Boolean> lookup(int x, int z) {
            return () -> {
                var repo = DhApi.Delayed.terrainRepo;
                //DH demands a cache, it only helps when asking for many columns of the same place
                try (var cache = repo.createSoftCache()) {
                    var column = repo.getColumnDataAtBlockPos(level, x, z, cache);
                    if (!column.success || column.payload == null) return false;
                    for (var point : column.payload) {
                        if (point != null && point.blockStateWrapper != null && !point.blockStateWrapper.isAir()) return true;
                    }
                    return false;
                }
            };
        }

        @Override
        public Callable<byte[]> light(int sectionX, int sectionY, int sectionZ) {
            return () -> {
                var repo = DhApi.Delayed.terrainRepo;
                try (var cache = repo.createSoftCache()) {
                    var chunk = repo.getAllTerrainDataAtChunkPos(level, sectionX, sectionZ, cache);
                    if (!chunk.success || chunk.payload == null) return null;
                    byte[] light = new byte[4096];
                    Arrays.fill(light, (byte) 15);
                    int bottom = sectionY << 4;
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            for (var point : chunk.payload[x][z]) {
                                if (point == null) continue;
                                byte value = (byte) (point.blockLightLevel << 4 | point.skyLightLevel);
                                for (int y = Math.max(bottom, point.bottomYBlockPos); y < Math.min(bottom + 16, point.topYBlockPos); y++) {
                                    light[LodTerrain.lightIndex(x, y, z)] = value;
                                }
                            }
                        }
                    }
                    return light;
                }
            };
        }
    }

    //DH's far fog (shaders/fog/fog.frag): over the fraction t of the LOD range between start and end, from min to max
    // thickness, linear or exponential. shortcut: DH's height fog is left out, it's off by default; add it if
    // someone fogs their valleys and trains stand out.
    private static DistantTrainRenderer.Fog fog(DhApiFogRenderParam param, double range) {
        float start = (float) (param.getFarFogStartPercent() * range), end = (float) (param.getFarFogEndPercent() * range);
        if (Math.abs(end - start) <= 1) return null;
        double min = param.getFarFogMinThickness(), thickness = param.getFarFogMaxThickness() - min;
        double density = param.getFarFogDensity();
        var falloff = param.getFarFogFalloff();
        float[] colour = param.getFogColor().getRGBColorComponents(null);
        //DH measures fog only horizontally unless it mixes in its height fog spherically
        var shape = param.getHeightFogMixingMode() == EDhApiHeightFogMixMode.SPHERICAL
                ? DistantTrainRenderer.Fog.Shape.SPHERE : DistantTrainRenderer.Fog.Shape.HORIZONTAL;
        return new DistantTrainRenderer.Fog(start, end, colour, shape, t -> switch (falloff) {
            case LINEAR -> min + thickness * Math.min(Math.max(t, 0), 1);
            case EXPONENTIAL -> min + thickness - thickness / Math.exp(Math.max(t, 0) * density);
            case EXPONENTIAL_SQUARED -> {
                double x = Math.max(t, 0) * density;
                yield min + thickness - thickness / Math.exp(x * x);
            }
        });
    }

    //DH's terrain depth this frame, null when it can't be had
    private static TrainDepth.Source depth() {
        var proxy = DhApi.Delayed.renderProxy;
        if (proxy == null || inverseDhViewProjection == null) return null;
        var texture = proxy.getDhDepthTextureGlId();
        if (!texture.success || texture.payload == null || texture.payload <= 0) return null;
        return new TrainDepth.Source(texture.payload, new Matrix4d(inverseDhViewProjection),
                proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE);
    }

    //DH's matrices are row major (m<row><column>), JOML's constructor takes columns
    private static Matrix4f joml(DhApiMat4f m) {
        return new Matrix4f(m.m00, m.m10, m.m20, m.m30, m.m01, m.m11, m.m21, m.m31,
                m.m02, m.m12, m.m22, m.m32, m.m03, m.m13, m.m23, m.m33);
    }

    //Once, instead of failing every frame
    private static void disable(Throwable e) {
        available = false;
        LOGGER.warn("Distant Horizons support disabled, this Distant Horizons version isn't supported: {}", e.toString());
    }
}
