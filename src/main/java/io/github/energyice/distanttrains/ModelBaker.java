package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import io.github.energyice.distanttrains.link.CarriageModelFormat;
import io.github.energyice.distanttrains.link.ModelLink;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.ArrayDeque;

//Client side of the BlueMap overlay's models (ModelLink in Distant Trains Link): bakes the carriages the server sends,
// within the bake budget, and sends each back as a model (CarriageExport). Always answers, also with "none", so the
// server can move on.
@Mod.EventBusSubscriber(modid = DistantTrains.MOD_ID, value = Dist.CLIENT)
final class ModelBaker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ArrayDeque<ModelLink.BakeModel> queue = new ArrayDeque<>();

    private ModelBaker() {}

    static void onBakeModel(ModelLink.BakeModel bake) {
        if (DistantTrainsConfig.client().bakeForServer.get()) queue.add(bake);
        else ModelLink.reply(bake.id(), null);
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || queue.isEmpty()) return;
        var bake = queue.poll();
        byte[] model = null;
        try {
            var tag = BakeClient.read(bake.data());
            //Skins on their way: later, after the others
            if (!Aw.ready(tag)) {
                queue.add(bake);
                return;
            }
            if (!CarriageCache.takeSpareBake()) {
                queue.addFirst(bake);
                return;
            }
            var carriage = CarriageCache.parse(tag);
            if (carriage != null) model = CarriageExport.export(carriage);
            //Skins with very many faces: better the carriage without them than none
            if (model != null && model.length > CarriageModelFormat.MAX_COMPRESSED && Aw.LOADED) {
                Aw.hidden = true;
                try {
                    model = CarriageExport.export(carriage);
                } finally {
                    Aw.hidden = false;
                }
            }
            if (model != null && model.length > CarriageModelFormat.MAX_COMPRESSED) {
                LOGGER.warn("Carriage {} of train {} is too big to send to the server's map", bake.id().index(), bake.id().train());
                model = null;
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Couldn't bake carriage {} of train {} for the server's map", bake.id().index(), bake.id().train(), e);
        }
        ModelLink.reply(bake.id(), model);
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        queue.clear();
    }
}
