package io.github.energyice.distanttrains.link;

import net.minecraft.network.FriendlyByteBuf;

import java.util.UUID;

//A carriage on the rail network: its train and its place in the train
public record CarriageId(UUID train, int index) {
    public void write(FriendlyByteBuf buffer) {
        buffer.writeUUID(train);
        buffer.writeVarInt(index);
    }

    public static CarriageId read(FriendlyByteBuf buffer) {
        return new CarriageId(buffer.readUUID(), buffer.readVarInt());
    }
}
