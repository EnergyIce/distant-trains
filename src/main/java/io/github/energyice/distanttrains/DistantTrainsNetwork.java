package io.github.energyice.distanttrains;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

//The optional server part: /distanttrains bake sends carriages to a client that has never seen them up close. Either
// side works without the other, the channel is only used when both have the mod.
//  server -> client  Offer:    every carriage the server can send, and whether to send them all again (force)
//  client -> server  Request:  the carriages the client wants
//  server -> client  Carriage: one carriage, in the format of the client's carriage cache, compressed
// For the BlueMap integration (BlueMapTrains):
//  server -> client  BakeModel: a carriage as in Carriage, to be baked and sent back
//  client -> server  ModelPart: the baked model (CarriageModelFormat) in pieces, in order; total 0 means none comes
public final class DistantTrainsNetwork {
    private static final String VERSION = "2";
    //Vanilla's limit for a custom packet to the server is 32767 bytes, leave room for the rest of the packet
    public static final int MODEL_PART = 30000;
    //Takes model parts while the BlueMap integration runs, server thread
    public static volatile BiConsumer<ServerPlayer, ModelPart> modelReceiver;
    static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(DistantTrains.MOD_ID, "main"), () -> VERSION,
            NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));

    public record CarriageId(UUID train, int index) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeUUID(train);
            buffer.writeVarInt(index);
        }

        static CarriageId read(FriendlyByteBuf buffer) {
            return new CarriageId(buffer.readUUID(), buffer.readVarInt());
        }
    }

    record Offer(List<CarriageId> carriages, boolean force) {}

    record Request(List<CarriageId> carriages) {}

    record Carriage(CarriageId id, byte[] data) {}

    public record BakeModel(CarriageId id, byte[] data) {}

    public record ModelPart(CarriageId id, int total, int offset, byte[] data) {}

    private DistantTrainsNetwork() {}

    static void register() {
        int id = 0;
        CHANNEL.messageBuilder(Offer.class, id++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((offer, buffer) -> {
                    writeIds(buffer, offer.carriages());
                    buffer.writeBoolean(offer.force());
                })
                .decoder(buffer -> new Offer(readIds(buffer), buffer.readBoolean()))
                .consumerMainThread((offer, context) -> client(() -> BakeClient.onOffer(offer)))
                .add();
        CHANNEL.messageBuilder(Request.class, id++, NetworkDirection.PLAY_TO_SERVER)
                .encoder((request, buffer) -> writeIds(buffer, request.carriages()))
                .decoder(buffer -> new Request(readIds(buffer)))
                .consumerMainThread((request, context) -> {
                    ServerPlayer player = context.get().getSender();
                    if (player != null) BakeServer.onRequest(player, request.carriages());
                })
                .add();
        CHANNEL.messageBuilder(Carriage.class, id++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((carriage, buffer) -> {
                    carriage.id().write(buffer);
                    buffer.writeByteArray(carriage.data());
                })
                .decoder(buffer -> new Carriage(CarriageId.read(buffer), buffer.readByteArray()))
                .consumerMainThread((carriage, context) -> client(() -> BakeClient.onCarriage(carriage)))
                .add();
        CHANNEL.messageBuilder(BakeModel.class, id++, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((bake, buffer) -> {
                    bake.id().write(buffer);
                    buffer.writeByteArray(bake.data());
                })
                .decoder(buffer -> new BakeModel(CarriageId.read(buffer), buffer.readByteArray()))
                .consumerMainThread((bake, context) -> client(() -> ModelBaker.onBakeModel(bake)))
                .add();
        CHANNEL.messageBuilder(ModelPart.class, id++, NetworkDirection.PLAY_TO_SERVER)
                .encoder((part, buffer) -> {
                    part.id().write(buffer);
                    buffer.writeVarInt(part.total());
                    buffer.writeVarInt(part.offset());
                    buffer.writeByteArray(part.data());
                })
                .decoder(buffer -> new ModelPart(CarriageId.read(buffer), buffer.readVarInt(), buffer.readVarInt(),
                        buffer.readByteArray(MODEL_PART)))
                .consumerMainThread((part, context) -> {
                    ServerPlayer player = context.get().getSender();
                    var receiver = modelReceiver;
                    if (player != null && receiver != null) receiver.accept(player, part);
                })
                .add();
    }

    //Handlers that touch client only classes, kept out of reach of a dedicated server
    private static void client(Runnable handler) {
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> handler);
    }

    public static boolean present(ServerPlayer player) {
        return CHANNEL.isRemotePresent(player.connection.connection);
    }

    public static void send(ServerPlayer player, Object message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    private static void writeIds(FriendlyByteBuf buffer, List<CarriageId> ids) {
        buffer.writeVarInt(ids.size());
        ids.forEach(id -> id.write(buffer));
    }

    private static List<CarriageId> readIds(FriendlyByteBuf buffer) {
        int count = buffer.readVarInt();
        //A broken or hostile count can't make us allocate more than the packet could hold
        List<CarriageId> ids = new ArrayList<>(Math.min(count, buffer.readableBytes() / 17));
        for (int i = 0; i < count; i++) ids.add(CarriageId.read(buffer));
        return ids;
    }
}
