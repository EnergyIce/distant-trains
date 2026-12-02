package io.github.energyice.distanttrains.bluemap;

import com.simibubi.create.Create;
import io.github.energyice.distanttrains.BakeServer;
import io.github.energyice.distanttrains.CarriageModelFormat;
import io.github.energyice.distanttrains.DistantTrainsNetwork;
import io.github.energyice.distanttrains.DistantTrainsNetwork.CarriageId;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

//Which player's client bakes which carriage for the map: one carriage at a time per player with Distant Trains (and
// the permission level the config asks for), sent the carriage's blocks, answering with the model in parts. A carriage
// that fails or times out is asked for again a while later. Server thread only.
final class ModelUploads {
    private static final int ASK_INTERVAL = 20, TIMEOUT = 60 * 20, RETRY = 10 * 60 * 20;

    private static final class Pending {
        final CarriageId id;
        final long deadline;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        int total = -1;

        Pending(CarriageId id, long deadline) {
            this.id = id;
            this.deadline = deadline;
        }
    }

    private final Map<UUID, Pending> pending = new HashMap<>();
    //Uploaded and being checked, so nobody is asked for it meanwhile
    private final Set<CarriageId> checking = new HashSet<>();
    //Carriage -> tick from which it may be asked for again
    private final Map<CarriageId, Long> failed = new HashMap<>();
    private long ticks;

    void tick(MinecraftServer server, ModelStore store, int permission) {
        ticks++;
        pending.values().removeIf(upload -> {
            if (upload.deadline > ticks) return false;
            failed.put(upload.id, ticks + RETRY);
            return true;
        });
        failed.values().removeIf(until -> until <= ticks);
        if (ticks % ASK_INTERVAL != 0) return;

        var free = new ArrayDeque<ServerPlayer>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!pending.containsKey(player.getUUID()) && player.hasPermissions(permission) && DistantTrainsNetwork.present(player)) {
                free.add(player);
            }
        }
        if (free.isEmpty()) return;
        Set<CarriageId> busy = new HashSet<>(checking);
        pending.values().forEach(upload -> busy.add(upload.id));
        for (var train : Create.RAILWAYS.trains.values()) {
            for (int i = 0; i < train.carriages.size() && !free.isEmpty(); i++) {
                var id = new CarriageId(train.id, i);
                if (store.has(train.id.toString(), i) || busy.contains(id) || failed.containsKey(id)) continue;
                byte[] carriage = BakeServer.pack(server, id);
                if (carriage == null) {
                    failed.put(id, ticks + RETRY);
                    continue;
                }
                ServerPlayer player = free.poll();
                pending.put(player.getUUID(), new Pending(id, ticks + TIMEOUT));
                DistantTrainsNetwork.send(player, new DistantTrainsNetwork.BakeModel(id, carriage));
            }
            if (free.isEmpty()) return;
        }
    }

    //A part from a client. Returns the whole upload once complete, for checking (then call checked), else null.
    // Parts that weren't asked for, out of order, or beyond the size limit end the upload.
    byte[] onPart(ServerPlayer player, DistantTrainsNetwork.ModelPart part) {
        Pending upload = pending.get(player.getUUID());
        if (upload == null || !upload.id.equals(part.id())) return null;
        int received = upload.data.size();
        boolean valid = part.total() > 0 && part.total() <= CarriageModelFormat.MAX_COMPRESSED
                && (upload.total < 0 || upload.total == part.total())
                && part.offset() == received && part.data().length > 0 && received + part.data().length <= part.total();
        if (!valid) {
            pending.remove(player.getUUID());
            failed.put(upload.id, ticks + RETRY);
            return null;
        }
        upload.total = part.total();
        upload.data.write(part.data(), 0, part.data().length);
        if (upload.data.size() < upload.total) return null;
        pending.remove(player.getUUID());
        checking.add(upload.id);
        return upload.data.toByteArray();
    }

    void checked(CarriageId id, boolean accepted) {
        checking.remove(id);
        if (!accepted) failed.put(id, ticks + RETRY);
    }

    void forget(UUID player) {
        Pending upload = pending.remove(player);
        if (upload != null) failed.remove(upload.id);
    }
}
