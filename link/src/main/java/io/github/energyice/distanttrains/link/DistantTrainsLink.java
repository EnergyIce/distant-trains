package io.github.energyice.distanttrains.link;

import net.minecraftforge.fml.common.Mod;

//What Distant Trains and the BlueMap overlay share: the carriage model channel (ModelLink), the model format, and the
// carriage data the server sends. Bundled inside both, Forge loads the newest copy once.
@Mod(DistantTrainsLink.MOD_ID)
public final class DistantTrainsLink {
    public static final String MOD_ID = "distanttrains_link";

    public DistantTrainsLink() {
        ModelLink.init();
    }
}
