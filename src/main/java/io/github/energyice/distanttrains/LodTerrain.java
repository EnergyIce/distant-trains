package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.Util;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

//Where the LOD mod has terrain at all: it only knows places someone has been to (or that it generated), trains run
// through the rest of the world too. Asking reads the LOD mod's files, so it happens in the background, and the
// answers are kept per 64 block cell. All but the lookups themselves runs on the render thread.
final class LodTerrain {
    private static final Logger LOGGER = LogUtils.getLogger();
    static final int CELL_BITS = 6;
    //Cells without terrain are asked about again after this many ms, the LOD mod may have got some meanwhile
    private static final long RECHECK = 10_000;
    //At most this many lookups at a time, the rest ask again next frame: Voxy can't close its world while one waits
    private static final int MAX_LOOKUPS = 8;
    private static volatile boolean failed;
    private static LodTerrain current;

    //How an LOD mod is asked for terrain
    interface Source {
        //The world the answers are for, they are forgotten when it changes
        Object world();

        //Called on the render thread for a block column, the lookup it returns then runs once in the background
        Callable<Boolean> lookup(int x, int z) throws Exception;
    }

    private static final class Cell {
        //terrain and answered (when, 0 for never) are written by the lookup, which then ends asking
        volatile boolean terrain, asking;
        volatile long answered;
    }

    private final Object world;
    private final Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>();
    private final AtomicInteger lookups = new AtomicInteger();
    //One per world: a lookup Distant Horizons never answers because its world closed doesn't hold up the next world's
    private final ExecutorService lookupThread = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Create: Distant Trains LOD terrain lookup");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private LodTerrain(Object world) {
        this.world = world;
    }

    static void clear() {
        //Lookups already handed over still run, they have to let go of Voxy's world
        if (current != null) current.lookupThread.shutdown();
        current = null;
    }

    //Whether there is LOD terrain around a block column, null while that isn't known yet
    static Boolean at(Source source, int x, int z) {
        Object world = source.world();
        if (current == null || current.world != world) {
            clear();
            current = new LodTerrain(world);
        }
        Cell cell = current.cells.computeIfAbsent(ChunkPos.asLong(x >> CELL_BITS, z >> CELL_BITS), key -> new Cell());
        if (cell.terrain) return true;
        long answered = cell.answered;
        if (!cell.asking && (answered == 0 || Util.getMillis() - answered > RECHECK) && current.lookups.get() < MAX_LOOKUPS) {
            current.ask(source, cell, x, z);
        }
        return answered == 0 ? null : false;
    }

    private void ask(Source source, Cell cell, int x, int z) {
        Callable<Boolean> lookup;
        try {
            lookup = source.lookup(x, z);
        } catch (Exception | LinkageError e) {
            fail(e);
            cell.answered = Util.getMillis();
            return;
        }
        cell.asking = true;
        lookups.incrementAndGet();
        lookupThread.execute(() -> {
            try {
                cell.terrain = lookup.call();
            } catch (Exception | LinkageError e) {
                fail(e);
            } finally {
                cell.answered = Util.getMillis();
                cell.asking = false;
                lookups.decrementAndGet();
            }
        });
    }

    //Once, instead of for every cell
    private static void fail(Throwable e) {
        if (failed) return;
        failed = true;
        LOGGER.warn("Couldn't ask the LOD mod where it has terrain, trains only show in loaded chunks there", e);
    }
}
