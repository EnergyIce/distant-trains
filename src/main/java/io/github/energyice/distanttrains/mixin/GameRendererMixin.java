package io.github.energyice.distanttrains.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

//LOD mods like Voxy copy their depth into the vanilla depth buffer, but anything past the vanilla far plane gets
// clamped onto it, so distant LOD hills can't hide dots behind them. Push the far plane past any LOD range.
// Depth precision barely changes: it depends on the near plane, not the far one, once far is much bigger than near.
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    //Fixed, so the projection doesn't change from frame to frame. Past Voxy's own far plane (48000), and far below
    // ~3M blocks where the float projection (near 0.05) degenerates and the frustum culls every chunk.
    @Unique
    private static final float DISTANTTRAINS_DEPTH_FAR = 65536;

    @Inject(method = "getDepthFar", at = @At("RETURN"), cancellable = true)
    private void distanttrains$coverDots(CallbackInfoReturnable<Float> cir) {
        cir.setReturnValue(Math.max(cir.getReturnValueF(), DISTANTTRAINS_DEPTH_FAR));
    }
}
