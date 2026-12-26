package io.github.energyice.distanttrains;

import net.createmod.catnip.config.ui.BaseConfigScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import io.github.energyice.distanttrains.link.ModelLink;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;

//Rendering is client side (DistantTrainRenderer). Optionally also on the server, for /distanttrains bake (BakeServer).
// On the client it also bakes carriage models for servers running BlueMap Create Track Overlay (ModelBaker).
@Mod(DistantTrains.MOD_ID)
public class DistantTrains {
    public static final String MOD_ID = "distanttrains";
    //Built with -Pdev (see build.gradle.kts): unfinished features (distant tracks) are available
    static final boolean IS_DEV_BUILD = ModList.get().getModContainerById(MOD_ID)
            .map(mod -> mod.getModInfo().getVersion().toString().endsWith("-dev")).orElse(false);

    public DistantTrains() {
        var context = ModLoadingContext.get();
        DistantTrainsConfig.register(context);
        DistantTrainsNetwork.register();
        if (FMLEnvironment.dist == Dist.CLIENT) Client.register(context);
    }

    //Separate class so a server never loads the client only classes
    private static final class Client {
        static void register(ModLoadingContext context) {
            ModelLink.clientBaker = ModelBaker::onBakeModel;
            FMLJavaModLoadingContext.get().getModEventBus().addListener(TrainDepth::registerShader);
            //Distant track models point into the block atlas, which is laid out anew
            if (IS_DEV_BUILD) FMLJavaModLoadingContext.get().getModEventBus().addListener((RegisterClientReloadListenersEvent event) ->
                    event.registerReloadListener((ResourceManagerReloadListener) manager -> DistantTracks.clear()));
            //Only touched with Distant Horizons present, its classes don't exist otherwise
            if (ModList.get().isLoaded("distanthorizons")) DistantHorizonsCompat.register();
            //Create's config screen, for the Config button in the mod list
            context.registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class,
                    () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new BaseConfigScreen(parent, MOD_ID)));
        }
    }
}
