package io.github.energyice.distanttrains;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.MipmapGenerator;
import net.minecraft.server.packs.resources.ResourceManager;

//The pictures of a carriage's outside for its L2 boxes (see CarriageShell), with mipmaps so they don't shimmer when
// they are only a few pixels on screen. Sharp pixels up close, like the game's own textures. Render thread only.
final class ImpostorTexture extends AbstractTexture {
    private static final int MAX_MIP_LEVELS = 4;

    //Takes ownership of the image
    ImpostorTexture(NativeImage image) {
        int levels = Math.min(MAX_MIP_LEVELS, 31 - Integer.numberOfLeadingZeros(Math.max(1, Math.min(image.getWidth(), image.getHeight()))));
        NativeImage[] mips = MipmapGenerator.generateMipLevels(new NativeImage[]{image}, levels);
        TextureUtil.prepareImage(getId(), levels, image.getWidth(), image.getHeight());
        for (int level = 0; level < mips.length; level++) {
            NativeImage mip = mips[level];
            mip.upload(level, 0, 0, 0, 0, mip.getWidth(), mip.getHeight(), false, true, levels > 0, true);
        }
    }

    @Override
    public void load(ResourceManager resources) {
        //Uploaded on creation, nothing to load
    }
}
