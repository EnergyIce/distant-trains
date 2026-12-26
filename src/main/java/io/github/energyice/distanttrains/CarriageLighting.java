package io.github.energyice.distanttrains;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;

import java.util.Set;
import java.util.function.BiFunction;

//Lets a lighting mod (Train Lights) light carriages, set by reflection so neither mod needs the other. Given a
// carriage as a level and its block positions, returns the level to tesselate it from. A returned level that is also a
// ToIntFunction<BlockPos> tells the block light a block shows to the outside, for the lower detail levels.
public final class CarriageLighting {
    public static volatile BiFunction<BlockAndTintGetter, Set<BlockPos>, BlockAndTintGetter> provider = (level, positions) -> level;

    //Set by the lighting mod when its light changed: carriage models are built again
    public static volatile boolean changed;

    private CarriageLighting() {}
}
