package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import io.github.energyice.distanttrains.DistantTrainsNetwork.CarriageId;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;

//Client side of the server's BlueMap models: bakes the carriages the server sends, within the bake budget, and sends
// each back as a model (CarriageExport). Always answers, also with "none", so the server can move on.
@Mod.EventBusSubscriber(modid = DistantTrains.MOD_ID, value = Dist.CLIENT)
final class ModelBaker {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ArrayDeque<DistantTrainsNetwork.BakeModel> queue = new ArrayDeque<>();

    private ModelBaker() {}

    static void onBakeModel(DistantTrainsNetwork.BakeModel bake) {
        if (DistantTrainsConfig.client().bakeForServer.get()) queue.add(bake);
        else reply(bake.id(), null);
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || queue.isEmpty() || !CarriageCache.takeBake()) return;
        var bake = queue.poll();
        byte[] model = null;
        try {
            var carriage = CarriageCache.parse(BakeClient.read(bake.data()));
            if (carriage != null) model = CarriageExport.export(carriage);
            if (model != null && model.length > CarriageModelFormat.MAX_COMPRESSED) {
                LOGGER.warn("Carriage {} of train {} is too big to send to the server's map", bake.id().index(), bake.id().train());
                model = null;
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Couldn't bake carriage {} of train {} for the server's map", bake.id().index(), bake.id().train(), e);
        }
        reply(bake.id(), model);
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        queue.clear();
    }

    private static void reply(CarriageId id, byte[] model) {
        if (model == null) {
            DistantTrainsNetwork.CHANNEL.sendToServer(new DistantTrainsNetwork.ModelPart(id, 0, 0, new byte[0]));
            return;
        }
        for (int offset = 0; offset < model.length; offset += DistantTrainsNetwork.MODEL_PART) {
            byte[] part = Arrays.copyOfRange(model, offset, Math.min(model.length, offset + DistantTrainsNetwork.MODEL_PART));
            DistantTrainsNetwork.CHANNEL.sendToServer(new DistantTrainsNetwork.ModelPart(id, model.length, offset, part));
        }
    }
}
