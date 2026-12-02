package io.github.energyice.distanttrains.mixin;

import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

//The single texture of a texture state, empty for none or several
@Mixin(RenderStateShard.EmptyTextureStateShard.class)
public interface TextureStateAccessor {
    @Invoker("cutoutTexture")
    Optional<ResourceLocation> distanttrains$texture();
}
