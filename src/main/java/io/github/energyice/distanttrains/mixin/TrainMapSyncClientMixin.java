package io.github.energyice.distanttrains.mixin;

import com.simibubi.create.compat.trainmap.TrainMapSyncClient;
import com.simibubi.create.compat.trainmap.TrainMapSyncPacket;
import io.github.energyice.distanttrains.DistantTrainRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//Every train map packet becomes a snapshot as it arrives. Watching TrainMapSyncClient once per frame lost the first of
// two packets arriving in the same frame, leaving a double step the interpolation took for a single one.
@Mixin(value = TrainMapSyncClient.class, remap = false)
public abstract class TrainMapSyncClientMixin {
    //TAIL: only when the packet was applied (it is ignored while nothing is requesting train map data)
    @Inject(method = "receive", at = @At("TAIL"))
    private static void distanttrains$snapshot(TrainMapSyncPacket packet, CallbackInfo ci) {
        DistantTrainRenderer.onTrainMapPacket();
    }
}
