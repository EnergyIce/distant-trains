package io.github.energyice.trackoverlay;

import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;

//Create's railways on BlueMap (BlueMapTrains), server side only
@Mod(TrackOverlay.MOD_ID)
public final class TrackOverlay {
    public static final String MOD_ID = "bluemap_trackoverlay";

    public TrackOverlay() {
        TrackOverlayConfig.register(ModLoadingContext.get());
        BlueMapTrains.register();
    }
}
