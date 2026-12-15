package io.github.energyice.distanttrains;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthDirection;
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
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.joml.Matrix4f;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.concurrent.Callable;

//Optional Distant Horizons support through its public API. Only touched once DistantTrains has seen DH installed,
// its classes don't exist otherwise.
// DH draws its LOD terrain into a framebuffer of its own and only copies the colour over, so the game's depth buffer
// knows nothing of it and distant trains would show through LOD hills. Its depth is copied in before the trains are
// drawn (lod_depth shader). Its fog and range are read from the same frame's render events.
final class DistantHorizonsCompat {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static boolean available = true;
    private static ShaderInstance depthShader;
    //Its own: the trains' builder is still being filled when this draws
    private static final BufferBuilder quad = new BufferBuilder(64);
    //This frame's, from DH's render events, cleared at the start of every frame: null when DH drew nothing
    private static Matrix4f inverseDhViewProjection;
    private static DhApiFogRenderParam fog;
    private static IDhApiLevelWrapper level;

    private DistantHorizonsCompat() {}

    static void register(IEventBus modBus) {
        modBus.addListener((RegisterShadersEvent event) -> {
            try {
                event.registerShader(new ShaderInstance(event.getResourceProvider(),
                        new ResourceLocation(DistantTrains.MOD_ID, "lod_depth"), DefaultVertexFormat.POSITION),
                        shader -> depthShader = shader);
            } catch (IOException e) {
                LOGGER.warn("Distant Horizons: LOD depth shader failed to load, trains show through LOD terrain", e);
            }
        });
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
                    new Terrain(Minecraft.getInstance().level, level));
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

    //Writes DH's terrain depth this frame into the game's depth buffer, where it's nearer than what is there.
    // projection, pose: the game's, as the trains are drawn with.
    static void writeDepth(Matrix4f projection, Matrix4f pose) {
        if (!available || depthShader == null || inverseDhViewProjection == null) return;
        try {
            var proxy = DhApi.Delayed.renderProxy;
            if (proxy == null) return;
            var texture = proxy.getDhDepthTextureGlId();
            if (!texture.success || texture.payload == null || texture.payload <= 0) return;
            //DH's normalized device coordinates -> camera relative world -> the game's clip space
            depthShader.safeGetUniform("DepthTransform").set(new Matrix4f(projection).mul(pose).mul(inverseDhViewProjection));
            depthShader.safeGetUniform("ReverseZ").set(proxy.getDepthDirection() == EDhApiDepthDirection.REVERSE_Z ? 1 : 0);
            depthShader.safeGetUniform("ZeroToOne").set(proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE ? 1 : 0);

            RenderSystem.setShader(() -> depthShader);
            RenderSystem.setShaderTexture(0, texture.payload);
            RenderSystem.colorMask(false, false, false, false);
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(515); //GL_LEQUAL, the game's default
            RenderSystem.disableCull();
            quad.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
            quad.vertex(-1, -1, 0).endVertex();
            quad.vertex(1, -1, 0).endVertex();
            quad.vertex(1, 1, 0).endVertex();
            quad.vertex(-1, 1, 0).endVertex();
            BufferUploader.drawWithShader(quad.end());
            RenderSystem.enableCull();
            RenderSystem.colorMask(true, true, true, true);
        } catch (RuntimeException | LinkageError e) {
            RenderSystem.colorMask(true, true, true, true);
            disable(e);
        }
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
