package io.github.energyice.distanttrains;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.Util;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

//Where the LOD mod has terrain at all: it only knows places someone has been to (or that it generated), trains run
// through the rest of the world too. And how light it is there, for trains in tunnels. Asking reads the LOD mod's
// files, so it happens in the background, and the answers are kept, per 64 block cell and per chunk section.
// All but the lookups themselves runs on the render thread.
final class LodTerrain {
    private static final Logger LOGGER = LogUtils.getLogger();
    static final int CELL_BITS = 6;
    //Cells without terrain are asked about again after this many ms, the LOD mod may have got some meanwhile
    private static final long RECHECK = 10_000;
    //At most this many lookups at a time, the rest ask again next frame: Voxy can't close its world while one waits
    private static final int MAX_LOOKUPS = 8;
    //The same for light, which is asked for far more often, so it never holds up the lookups for terrain
    private static final int MAX_LIGHT_LOOKUPS = 4;
    //Light is asked about again after this many ms, someone may have built a tunnel
    private static final long LIGHT_RECHECK = 60_000;
    //Chunk sections whose light is kept, 4 KB each
    private static final int LIGHT_SECTIONS = 512;
    //What light() returns while it isn't known yet
    static final int UNKNOWN = -1;
    private static final int DAYLIGHT = 15;
    private static volatile boolean failed;
    private static LodTerrain current;

    //How an LOD mod is asked for terrain
    interface Source {
        //The world the answers are for, they are forgotten when it changes
        Object world();

        //Called on the render thread for a block column, the lookup it returns then runs once in the background
        Callable<Boolean> lookup(int x, int z) throws Exception;

        //The same for the light in a chunk section: 16 * block light + sky light per block, see lightIndex. Null for
        // none there
        Callable<byte[]> light(int sectionX, int sectionY, int sectionZ) throws Exception;
    }

    static int lightIndex(int x, int y, int z) {
        return (y & 15) << 8 | (z & 15) << 4 | x & 15;
    }

    private static final class Cell<T> {
        //answer and answered (when, 0 for never) are written by the lookup, which then ends asking
        volatile T answer;
        volatile boolean asking;
        volatile long answered;

        boolean due(long recheck) {
            return !asking && (answered == 0 || Util.getMillis() - answered > recheck);
        }
    }

    private final Object world;
    private final Long2ObjectOpenHashMap<Cell<Boolean>> cells = new Long2ObjectOpenHashMap<>();
    //Least recently used first
    private final Long2ObjectLinkedOpenHashMap<Cell<byte[]>> lights = new Long2ObjectLinkedOpenHashMap<>();
    private final AtomicInteger lookups = new AtomicInteger(), lightLookups = new AtomicInteger();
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

    private static LodTerrain of(Source source) {
        Object world = source.world();
        if (current == null || current.world != world) {
            clear();
            current = new LodTerrain(world);
        }
        return current;
    }

    //Whether there is LOD terrain around a block column, null while that isn't known yet
    static Boolean at(Source source, int x, int z) {
        LodTerrain terrain = of(source);
        Cell<Boolean> cell = terrain.cells.computeIfAbsent(ChunkPos.asLong(x >> CELL_BITS, z >> CELL_BITS), key -> new Cell<>());
        if (cell.answer != null && cell.answer) return true;
        long answered = cell.answered;
        if (cell.due(RECHECK) && terrain.lookups.get() < MAX_LOOKUPS) {
            terrain.ask(cell, terrain.lookups, () -> source.lookup(x, z));
        }
        return answered == 0 ? null : false;
    }

    //The light at a block as the LOD mod stored it, 16 * block light + sky light, or UNKNOWN. Daylight where it has none
    static int light(Source source, int x, int y, int z) {
        LodTerrain terrain = of(source);
        int sectionX = x >> 4, sectionY = y >> 4, sectionZ = z >> 4;
        long key = SectionPos.asLong(sectionX, sectionY, sectionZ);
        Cell<byte[]> cell = terrain.lights.getAndMoveToLast(key);
        if (cell == null) {
            cell = new Cell<>();
            terrain.lights.putAndMoveToLast(key, cell);
            if (terrain.lights.size() > LIGHT_SECTIONS) terrain.lights.removeFirst();
        }
        long answered = cell.answered;
        if (cell.due(LIGHT_RECHECK) && terrain.lightLookups.get() < MAX_LIGHT_LOOKUPS) {
            terrain.ask(cell, terrain.lightLookups, () -> source.light(sectionX, sectionY, sectionZ));
        }
        if (answered == 0) return UNKNOWN;
        byte[] light = cell.answer;
        return light == null ? DAYLIGHT : light[lightIndex(x, y, z)] & 255;
    }

    //source: gives the Source's lookup, called right away
    private <T> void ask(Cell<T> cell, AtomicInteger running, Callable<Callable<T>> source) {
        Callable<T> lookup;
        try {
            lookup = source.call();
        } catch (Exception | LinkageError e) {
            fail(e);
            cell.answered = Util.getMillis();
            return;
        }
        cell.asking = true;
        running.incrementAndGet();
        lookupThread.execute(() -> {
            try {
                cell.answer = lookup.call();
            } catch (Exception | LinkageError e) {
                fail(e);
            } finally {
                cell.answered = Util.getMillis();
                cell.asking = false;
                running.decrementAndGet();
            }
        });
    }

    //Once, instead of for every cell
    private static void fail(Throwable e) {
        if (failed) return;
        failed = true;
        LOGGER.warn("Couldn't ask the LOD mod about its terrain, trains may be missing or too bright outside loaded chunks", e);
    }
}
