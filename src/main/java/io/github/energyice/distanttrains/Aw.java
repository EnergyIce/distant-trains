package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.fml.ModList;

import java.util.Set;
import java.util.function.Consumer;

//The only way to AwSkins: it links against Armourer's Workshop, so it must not even load without it, and another AW
// version than it was made for turns it off with one warning.
final class Aw {
    static final boolean LOADED = ModList.get().isLoaded("armourers_workshop");
    //While set, carriages are built without skins (a BlueMap export that got too big with them)
    static boolean hidden;
    private static boolean broken;

    private Aw() {}

    //One quad or triangle of a skin. vertices: per vertex x, y, z, u, v, normal x, y, z, red, green, blue, alpha
    record Face(ResourceLocation texture, boolean translucent, boolean emissive, float[] vertices) {
        static final int STRIDE = 12;
    }

    static boolean ready(CompoundTag carriage) {
        if (!LOADED || broken || carriage == null) return true;
        try {
            return AwSkins.ready(carriage);
        } catch (RuntimeException | LinkageError e) {
            fail(e);
            return true;
        }
    }

    static void faces(BlockEntity blockEntity, BlockPos pos, Consumer<Face> output) {
        if (!LOADED || broken || hidden) return;
        try {
            AwSkins.faces(blockEntity, pos, output);
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    //The colour at a texture coordinate of a face, -1 if see-through there
    static int colour(Face face, float u, float v) {
        try {
            return AwSkins.colour(face, u, v);
        } catch (RuntimeException | LinkageError e) {
            fail(e);
            return -1;
        }
    }

    //The skins of a stored carriage that ready no longer waits for
    static Set<String> missing(CompoundTag carriage) {
        return LOADED && !broken ? AwSkins.missing(carriage) : Set.of();
    }

    //Skins that arrived after carriages were already built without them
    static Set<String> arrivedLate() {
        return LOADED && !broken ? AwSkins.arrivedLate() : Set.of();
    }

    static void clear() {
        if (!LOADED) return;
        try {
            AwSkins.clear();
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    private static void fail(Throwable e) {
        if (!broken) LogUtils.getLogger().warn("Couldn't read Armourer's Workshop skins, carriages are shown without them", e);
        broken = true;
    }
}
