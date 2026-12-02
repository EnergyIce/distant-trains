package io.github.energyice.distanttrains.link;

import com.simibubi.create.Create;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;
import java.util.UUID;

//A carriage's blocks on the server, whether its entity is loaded or not, and which way round they are: shared by
// Distant Trains' /distanttrains bake and the BlueMap overlay. Server thread only.
public final class ServerCarriage {
    //Cosine between a carriage's axis and its anchors needed to tell which way round it is
    private static final double MIN_AGREEMENT = 0.3;

    //forward: the contraption direction pointing to the carriage's leading end
    public record Resolved(Carriage carriage, CarriageContraption contraption, Direction forward) {}

    private ServerCarriage() {}

    //null if the carriage doesn't exist, is between dimensions, or its orientation can't be told
    public static Resolved resolve(MinecraftServer server, UUID trainId, int index) {
        Train train = Create.RAILWAYS.trains.get(trainId);
        if (train == null || index < 0 || index >= train.carriages.size()) return null;
        Carriage carriage = train.carriages.get(index);
        var dimensions = carriage.getPresentDimensions();
        if (dimensions.size() != 1) return null;
        var level = server.getLevel(dimensions.get(0));
        var dimensional = carriage.getDimensionalIfPresent(dimensions.get(0));
        if (level == null || dimensional == null || dimensional.rotationAnchors.either(Objects::isNull)) return null;

        CarriageContraptionEntity entity = carriage.anyAvailableEntity();
        if (entity == null) {
            //Not loaded: a detached copy from its saved data, turned to where its anchors are now
            CompoundTag saved = carriage.write(new DimensionPalette()).getCompound("Entity");
            if (saved.isEmpty()) return null;
            if (!(EntityType.create(saved, level).orElse(null) instanceof CarriageContraptionEntity detached)) return null;
            dimensional.alignEntity(detached);
            entity = detached;
        }
        if (!(entity.getContraption() instanceof CarriageContraption contraption)) return null;

        //Which way round the carriage is: its assembly axis in the world against its leading direction
        Vec3 forward = dimensional.rotationAnchors.getFirst().subtract(dimensional.rotationAnchors.getSecond());
        Direction along = contraption.getAssemblyDirection();
        Vec3 bogey = Vec3.atBottomCenterOf(BlockPos.ZERO);
        Vec3 alongWorld = entity.toGlobalVector(bogey.add(Vec3.atLowerCornerOf(along.getNormal())), 1)
                .subtract(entity.toGlobalVector(bogey, 1));
        double agreement = alongWorld.normalize().dot(forward.normalize());
        if (Math.abs(agreement) < MIN_AGREEMENT || Double.isNaN(agreement)) return null;
        return new Resolved(carriage, contraption, agreement < 0 ? along.getOpposite() : along);
    }
}
