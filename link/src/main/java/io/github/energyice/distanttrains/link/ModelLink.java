package io.github.energyice.distanttrains.link;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

//Carriage models baked by players' clients for a server: the BlueMap overlay asks, Distant Trains on the client bakes.
// Either side works without the other, the channel is only used when both have it.
//  server -> client  BakeModel: a carriage's blocks (CarriageData), to be baked and sent back
//  client -> server  ModelPart: the baked model (CarriageModelFormat) in pieces, in order; total 0 means none comes
public final class ModelLink {
    private static final String VERSION = "1";
    //Vanilla's limit for a custom packet to the server is 32767 bytes, leave room for the rest of the packet
    public static final int MODEL_PART = 30000;
    //Set by the BlueMap overlay while it takes models, called on the server thread
    public static volatile BiConsumer<ServerPlayer, ModelPart> serverReceiver;
    //Set by Distant Trains on the client, called on the client thread; without it every request is answered with none
    public static volatile Consumer<BakeModel> clientBaker;
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(DistantTrainsLink.MOD_ID, "models"), () -> VERSION,
            NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));

    public record BakeModel(CarriageId id, byte[] data) {}

    public record ModelPart(CarriageId id, int total, int offset, byte[] data) {}

    static {
        CHANNEL.messageBuilder(BakeModel.class, 0, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((bake, buffer) -> {
                    bake.id().write(buffer);
                    buffer.writeByteArray(bake.data());
                })
                .decoder(buffer -> new BakeModel(CarriageId.read(buffer), buffer.readByteArray()))
                .consumerMainThread((bake, context) -> {
                    var baker = clientBaker;
                    if (baker != null) baker.accept(bake);
                    else reply(bake.id(), null);
                })
                .add();
        CHANNEL.messageBuilder(ModelPart.class, 1, NetworkDirection.PLAY_TO_SERVER)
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
                    var receiver = serverReceiver;
                    if (player != null && receiver != null) receiver.accept(player, part);
                })
                .add();
    }

    private ModelLink() {}

    //Registers the channel (the static block above), called while mods are constructed
    static void init() {}

    //Whether the player's client has the channel; it still answers with none unless Distant Trains bakes
    public static boolean present(ServerPlayer player) {
        return CHANNEL.isRemotePresent(player.connection.connection);
    }

    public static void send(ServerPlayer player, BakeModel bake) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), bake);
    }

    //Client: the model for a BakeModel, null for none
    public static void reply(CarriageId id, byte[] model) {
        if (model == null) {
            CHANNEL.sendToServer(new ModelPart(id, 0, 0, new byte[0]));
            return;
        }
        for (int offset = 0; offset < model.length; offset += MODEL_PART) {
            CHANNEL.sendToServer(new ModelPart(id, model.length, offset, Arrays.copyOfRange(model, offset, Math.min(model.length, offset + MODEL_PART))));
        }
    }
}
