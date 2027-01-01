package io.github.energyice.distanttrains;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.renderer.LightTexture;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

//A carriage's vertices, baked in full daylight, that can be drawn in the light of where the carriage is. That changes
// the vertices' light itself, the one thing both the game's shaders and shader packs go by. Costs nothing until the
// carriage leaves the daylight, then one small upload whenever the light changes.
final class TrainBuffer extends VertexBuffer {
    static final int DAYLIGHT = LightTexture.pack(0, 15);

    //Each vertex's own block light (lamps, windows), in light map coordinates: 16 per level. Null without light
    private byte[] glow;
    //Which vertex attribute the light is, and the buffer it comes from once it isn't the baked one
    private int attribute, lightBuffer;
    private int light = DAYLIGHT;

    TrainBuffer() {
        super(Usage.STATIC);
    }

    @Override
    public void upload(BufferBuilder.RenderedBuffer rendered) {
        var format = rendered.drawState().format();
        attribute = format.getElements().indexOf(DefaultVertexFormat.ELEMENT_UV2);
        if (attribute >= 0) {
            ByteBuffer vertices = rendered.vertexBuffer().order(ByteOrder.nativeOrder());
            int first = vertices.position() + format.getOffset(attribute), stride = format.getVertexSize();
            glow = new byte[rendered.drawState().vertexCount()];
            for (int v = 0; v < glow.length; v++) glow[v] = (byte) Math.min(240, vertices.getShort(first + v * stride));
        }
        super.upload(rendered);
    }

    //Lights the carriage, call while bound. packed: the light around it
    void light(int packed) {
        if (packed == light || glow == null) return;
        light = packed;
        int block = LightTexture.block(packed) << 4;
        short sky = (short) (LightTexture.sky(packed) << 4);
        ShortBuffer data = MemoryUtil.memAllocShort(glow.length * 2);
        try {
            for (byte own : glow) data.put((short) Math.max(own & 255, block)).put(sky);
            data.flip();
            boolean first = lightBuffer == 0;
            if (first) lightBuffer = GlStateManager._glGenBuffers();
            GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, lightBuffer);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, data, GL15C.GL_DYNAMIC_DRAW);
            if (first) GL30C.glVertexAttribIPointer(attribute, 2, GL15C.GL_SHORT, 4, 0);
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    @Override
    public void close() {
        super.close();
        if (lightBuffer != 0) GlStateManager._glDeleteBuffers(lightBuffer);
        lightBuffer = 0;
    }
}
