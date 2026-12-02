package io.github.energyice.distanttrains;

import net.createmod.catnip.config.ui.BaseConfigScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.ConfigScreenHandler;
import io.github.energyice.distanttrains.bluemap.BlueMapTrains;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

//Rendering is client side (DistantTrainRenderer). Optionally also on the server, for /distanttrains bake (BakeServer)
// and Create's railways on BlueMap (BlueMapTrains).
@Mod(DistantTrains.MOD_ID)
public class DistantTrains {
    public static final String MOD_ID = "distanttrains";

    public DistantTrains() {
        var context = ModLoadingContext.get();
        DistantTrainsConfig.register(context);
        DistantTrainsNetwork.register();
        //Only touched with BlueMap present, its classes don't exist otherwise
        if (ModList.get().isLoaded("bluemap")) BlueMapTrains.register();
        if (FMLEnvironment.dist == Dist.CLIENT) ConfigScreen.register(context);
    }

    //Separate class so a server never loads the client only screen classes
    private static final class ConfigScreen {
        static void register(ModLoadingContext context) {
            //Create's config screen, for the Config button in the mod list
            context.registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class,
                    () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new BaseConfigScreen(parent, MOD_ID)));
        }
    }
}
