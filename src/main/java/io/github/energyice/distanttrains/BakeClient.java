package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import io.github.energyice.distanttrains.DistantTrainsNetwork.CarriageId;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.slf4j.Logger;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import java.util.zip.GZIPInputStream;

//Client side of /distanttrains bake (see BakeServer)
final class BakeClient {
    private static final Logger LOGGER = LogUtils.getLogger();
    //Uncompressed size a sent carriage may have, so a hostile server can't make us allocate without end
    private static final long MAX_CARRIAGE_SIZE = 64L * 1024 * 1024;

    private BakeClient() {}

    //Asks for the carriages missing from the cache, or all of them when forced. Nothing while storing is turned off.
    static void onOffer(DistantTrainsNetwork.Offer offer) {
        List<CarriageId> wanted = !DistantTrainsConfig.client().capture.get() ? List.of()
                : offer.carriages().stream().filter(id -> offer.force() || !CarriageCache.stored(id.train(), id.index())).toList();
        DistantTrainsNetwork.CHANNEL.sendToServer(new DistantTrainsNetwork.Request(wanted));
    }

    //A carriage as the server sends it, see BakeServer.pack
    static CompoundTag read(byte[] data) throws IOException {
        return NbtIo.read(new DataInputStream(new BufferedInputStream(new GZIPInputStream(new ByteArrayInputStream(data)))),
                new NbtAccounter(MAX_CARRIAGE_SIZE));
    }

    static void onCarriage(DistantTrainsNetwork.Carriage carriage) {
        try {
            CarriageCache.store(carriage.id().train(), carriage.id().index(), read(carriage.data()));
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Couldn't read carriage {} of train {} from the server", carriage.id().index(), carriage.id().train(), e);
        }
    }
}
