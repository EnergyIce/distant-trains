package io.github.energyice.distanttrains;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraftforge.client.event.RegisterShadersEvent;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL30C;
import org.slf4j.Logger;

import java.io.IOException;
import java.lang.reflect.Method;

//A depth buffer of their own for distant trains. The game's starts 0.05 blocks in front of the camera, which leaves it
// steps of 7 blocks at a distance of 2500 and 30 at 5000: trains in tunnels showed through the ground. LOD mods keep a
// far more exact one for their terrain. Both are copied into one that starts shortly before the nearest train, trains
// are drawn against that, and the result goes back into the game's for what is drawn later (clouds, rain).
final class TrainDepth {
    private static final Logger LOGGER = LogUtils.getLogger();
    //Where the LOD mods' own start, starting further away gains nothing
    private static final double MAX_NEAR = 8;
    //Normalized device coordinates span 2 for the 2^24 steps of the depth buffer
    private static final double STEP = 2.0 / (1 << 24);
    //The game's depth has the LOD terrain as well, rounded to its coarse steps. Moved back this many of them it stays
    // behind the exact one. Real chunks move by less than a block.
    private static final int GAME_STEPS_BACK = 4;

    private static ShaderInstance shader;
    private static final BufferBuilder quad = new BufferBuilder(64);
    private static int framebuffer, texture, width, height;
    private static final Method irisApi, irisShadersOn, unlockDepth;
    private static int packFramebuffer, packDepth, before, merged, after, packWidth, packHeight;
    private static boolean underPack, reportedPack;

    static {
        Method api = null, shadersOn = null;
        try {
            //Also Oculus'
            Class<?> iris = Class.forName("net.irisshaders.iris.api.v0.IrisApi", false, TrainDepth.class.getClassLoader());
            api = iris.getMethod("getInstance");
            shadersOn = iris.getMethod("isShaderPackInUse");
        } catch (ReflectiveOperationException | LinkageError e) {
            //Not installed
        }
        irisApi = api;
        irisShadersOn = shadersOn;
        Method unlock = null;
        try {
            unlock = Class.forName("net.irisshaders.iris.gl.blending.DepthColorStorage", false, TrainDepth.class.getClassLoader())
                    .getMethod("unlockDepthColor");
        } catch (ReflectiveOperationException | LinkageError e) {
            //Not installed, or a version without it: the game's depth has to do
        }
        unlockDepth = unlock;
    }

    private TrainDepth() {}

    //An LOD mod's terrain depth. inverseViewProjection: its normalized device coordinates -> camera relative world.
    // zeroToOne: those go from 0 to 1 in depth, not from -1.
    record Source(int texture, Matrix4d inverseViewProjection, boolean zeroToOne) {}

    static void registerShader(RegisterShadersEvent event) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    new ResourceLocation(DistantTrains.MOD_ID, "lod_depth"), DefaultVertexFormat.POSITION), loaded -> shader = loaded);
        } catch (IOException e) {
            LOGGER.warn("Depth shader failed to load, trains show through terrain in front of them", e);
        }
    }

    //The projection to draw trains with, up to end(). projection, pose: the game's. lod: null without an LOD mod.
    // nearest: distance of the nearest train. bias: depth steps trains are drawn closer.
    static Matrix4f begin(Minecraft mc, Matrix4f projection, Matrix4f pose, DistantTrainRenderer.Lod lod, double nearest, double bias) {
        var main = mc.getMainRenderTarget();
        underPack = false;
        boolean pack = shaderPackOn();
        if (pack && shader != null && unlockDepth != null && lod.depth() != null) {
            beginUnderPack(main.getDepthTextureId(), main.width, main.height, lod.depth(), projection, pose);
            active = false;
            return closer(new Matrix4d(projection), bias);
        }
        active = shader != null && (lod.lodTerrain() == null || lod.depth() != null) && !Minecraft.useShaderTransparency()
                && !pack && GlStateManager._getInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING) == main.frameBufferId;
        if (!active) {
            //Someone else's framebuffer, or an LOD mod that doesn't hand out its depth: the game's has to do
            if (shader != null && lod.depth() != null && lod.copyDepth()) copy(lod.depth(), projection, pose);
            return closer(new Matrix4d(projection), bias);
        }
        //A quarter: in the corners of a wide view the distance along the view direction is that much shorter
        double near = Mth.clamp(nearest / 4, GameRenderer.PROJECTION_Z_NEAR, MAX_NEAR);
        Matrix4d trains = startingAt(projection, near, mc.gameRenderer.getDepthFar());
        bind(main.getColorTextureId(), main.width, main.height);
        RenderSystem.depthMask(true);
        RenderSystem.clearDepth(1);
        RenderSystem.clear(GL30C.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        copy(main.getDepthTextureId(), false, new Matrix4d(trains).mul(new Matrix4d(projection).invert())
                .translate(0, 0, GAME_STEPS_BACK * STEP));
        if (lod.depth() != null) copy(lod.depth(), trains, pose);
        toGame = new Matrix4d(projection).mul(new Matrix4d(trains).invert());
        return closer(trains, bias);
    }

    private static boolean active;
    private static Matrix4d toGame;

    //Shader packs draw with the game's depth and read it afterwards, so trains can't have a depth of their own, and the
    // LOD terrain isn't in it (packs keep it in the LOD mod's). It goes in while the trains are drawn, then comes out
    // again. shortcut: the game's depth has steps of blocks far away, distant trains in shallow tunnels may show.
    private static void beginUnderPack(int depth, int newWidth, int newHeight, Source lod, Matrix4f projection, Matrix4f pose) {
        if (!reportedPack) {
            reportedPack = true;
            //Trains are only hidden if the pack's framebuffers use the same depth texture as the game's
            int bound = GL30C.glGetFramebufferAttachmentParameteri(GL30C.GL_DRAW_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT,
                    GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            LOGGER.info("Shader pack depth: game {}, bound framebuffer {}, LOD {}", depth, bound, lod.texture());
        }
        if (packFramebuffer == 0) packFramebuffer = GlStateManager.glGenFramebuffers();
        underPack = true;
        packDepth = depth;
        packWidth = newWidth;
        packHeight = newHeight;
        inPackFramebuffer(() -> {
            before = snapshot(before);
            copy(lod, new Matrix4d(projection), pose);
            merged = snapshot(merged);
        });
    }

    private static void endUnderPack() {
        inPackFramebuffer(() -> {
            after = snapshot(after);
            shader.setSampler("Sampler1", merged);
            shader.setSampler("Sampler2", before);
            shader.safeGetUniform("Restore").set(1);
            //Without the depth test there are no depth writes, whatever the trains' draws left
            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL30C.GL_ALWAYS);
            RenderSystem.disableCull();
            draw(after);
            RenderSystem.enableCull();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthFunc(GL30C.GL_LEQUAL);
            shader.safeGetUniform("Restore").set(0);
        });
    }

    //Runs on the game's depth, leaving the framebuffers bound as the pack had them
    private static void inPackFramebuffer(Runnable task) {
        int drawBound = GlStateManager._getInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int readBound = GlStateManager._getInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, packFramebuffer);
        GlStateManager._glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_TEXTURE_2D, packDepth, 0);
        task.run();
        GlStateManager._glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawBound);
        GlStateManager._glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, readBound);
    }

    //A copy of the bound framebuffer's depth, in the same format so it compares exactly. Sampling the depth while
    // writing it isn't allowed.
    private static int snapshot(int into) {
        GlStateManager._bindTexture(packDepth);
        int format = GL30C.glGetTexLevelParameteri(GL30C.GL_TEXTURE_2D, 0, GL30C.GL_TEXTURE_INTERNAL_FORMAT);
        int copy = into == 0 ? GlStateManager._genTexture() : into;
        GlStateManager._bindTexture(copy);
        if (into == 0) {
            GlStateManager._texParameter(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MIN_FILTER, GL30C.GL_NEAREST);
            GlStateManager._texParameter(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MAG_FILTER, GL30C.GL_NEAREST);
        }
        GL30C.glCopyTexImage2D(GL30C.GL_TEXTURE_2D, 0, format, 0, 0, packWidth, packHeight, 0);
        return copy;
    }

    static void end(Minecraft mc) {
        if (underPack) endUnderPack();
        if (!active) return;
        mc.getMainRenderTarget().bindWrite(false);
        copy(texture, false, toGame);
    }

    //The game's projection with other near and far planes. What it does to depth is worked out from its last row (the
    // distance along the view direction), so view bobbing in it stays.
    static Matrix4d startingAt(Matrix4fc projection, double near, double far) {
        double scale = (far + near) / (far - near);
        return new Matrix4d(projection)
                .m02(scale * projection.m03()).m12(scale * projection.m13()).m22(scale * projection.m23())
                .m32(scale * projection.m33() - 2 * far * near / (far - near));
    }

    //Everything the given number of depth buffer steps closer, at the same spot on screen
    static Matrix4f closer(Matrix4d projection, double steps) {
        double ndc = steps * STEP;
        return new Matrix4f(new Matrix4d(projection)
                .m02(projection.m02() - ndc * projection.m03()).m12(projection.m12() - ndc * projection.m13())
                .m22(projection.m22() - ndc * projection.m23()).m32(projection.m32() - ndc * projection.m33()));
    }

    private static void copy(Source source, Matrix4fc projection, Matrix4f pose) {
        copy(source, new Matrix4d(projection), pose);
    }

    private static void copy(Source source, Matrix4d projection, Matrix4f pose) {
        copy(source.texture(), source.zeroToOne(), new Matrix4d(projection).mul(new Matrix4d(pose)).mul(source.inverseViewProjection()));
    }

    //Writes a depth texture into the bound framebuffer's depth, where it's nearer than what is there. transform: the
    // texture's normalized device coordinates -> the framebuffer's clip space.
    private static void copy(int from, boolean zeroToOne, Matrix4d transform) {
        shader.safeGetUniform("DepthTransform").set(new Matrix4f(transform));
        shader.safeGetUniform("ZeroToOne").set(zeroToOne ? 1 : 0);
        RenderSystem.colorMask(false, false, false, false);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL30C.GL_LEQUAL);
        RenderSystem.disableCull();
        draw(from);
        RenderSystem.enableCull();
        RenderSystem.colorMask(true, true, true, true);
    }

    //A full screen quad with the depth shader. Shader packs let shaders of other mods write neither colour nor depth,
    // Iris and Oculus lock both when one is applied.
    private static void draw(int from) {
        shader.setSampler("Sampler0", from);
        shader.apply();
        if (unlockDepth != null) {
            try {
                unlockDepth.invoke(null);
            } catch (ReflectiveOperationException e) {
                LOGGER.warn("Depth can't be written under this shader mod", e);
            }
            //The unlock puts back the masks from before the lock, colour stays off for this draw
            RenderSystem.colorMask(false, false, false, false);
        }
        quad.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
        quad.vertex(-1, -1, 0).endVertex();
        quad.vertex(1, -1, 0).endVertex();
        quad.vertex(1, 1, 0).endVertex();
        quad.vertex(-1, 1, 0).endVertex();
        BufferUploader.draw(quad.end());
        shader.clear();
    }

    //Our depth together with the game's colour
    private static void bind(int colour, int newWidth, int newHeight) {
        if (framebuffer == 0) {
            framebuffer = GlStateManager.glGenFramebuffers();
            texture = GlStateManager._genTexture();
        }
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, framebuffer);
        if (width != newWidth || height != newHeight) {
            width = newWidth;
            height = newHeight;
            GlStateManager._bindTexture(texture);
            GlStateManager._texParameter(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MIN_FILTER, GL30C.GL_NEAREST);
            GlStateManager._texParameter(GL30C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_MAG_FILTER, GL30C.GL_NEAREST);
            GlStateManager._texImage2D(GL30C.GL_TEXTURE_2D, 0, GL30C.GL_DEPTH_COMPONENT24, width, height, 0,
                    GL30C.GL_DEPTH_COMPONENT, GL30C.GL_FLOAT, null);
            GlStateManager._glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_ATTACHMENT, GL30C.GL_TEXTURE_2D, texture, 0);
        }
        //Every frame, the game makes a new one when the window is resized
        GlStateManager._glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_TEXTURE_2D, colour, 0);
    }

    //Shader packs draw into framebuffers of their own
    private static boolean shaderPackOn() {
        if (irisShadersOn == null) return false;
        try {
            return (boolean) irisShadersOn.invoke(irisApi.invoke(null));
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }
}
