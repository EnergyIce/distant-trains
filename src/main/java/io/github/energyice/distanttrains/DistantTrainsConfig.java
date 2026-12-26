package io.github.energyice.distanttrains;

import net.createmod.catnip.config.ConfigBase;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;

//Settings in Create's style: Catnip's ConfigBase (bundled with Create) for distanttrains-client.toml, and its config
// screen behind the Config button in the mod list (see DistantTrains)
@Mod.EventBusSubscriber(modid = DistantTrains.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class DistantTrainsConfig {
    private static Client client;
    private static Server server;

    private DistantTrainsConfig() {}

    static Client client() {
        return client;
    }

    public static Server server() {
        return server;
    }

    static void register(ModLoadingContext context) {
        client = register(context, new Client(), ModConfig.Type.CLIENT);
        server = register(context, new Server(), ModConfig.Type.SERVER);
    }

    private static <T extends ConfigBase> T register(ModLoadingContext context, T config, ModConfig.Type type) {
        config.specification = new ForgeConfigSpec.Builder().configure(builder -> {
            config.registerAll(builder);
            return config;
        }).getRight();
        context.registerConfig(type, config.specification);
        return config;
    }

    @SubscribeEvent
    public static void onLoad(ModConfigEvent.Loading event) {
        for (ConfigBase config : new ConfigBase[]{client, server}) {
            if (config != null && config.specification == event.getConfig().getSpec()) config.onLoad();
        }
    }

    @SubscribeEvent
    public static void onReload(ModConfigEvent.Reloading event) {
        for (ConfigBase config : new ConfigBase[]{client, server}) {
            if (config != null && config.specification == event.getConfig().getSpec()) config.onReload();
        }
    }

    //A preset stands in for the detail settings below it, CUSTOM leaves them to the player
    public enum Preset {
        CUSTOM(0, 0, 0, 0), PERFORMANCE(8, 3, 1.5f, 4), BALANCED(3, 1, 0.5f, 10), QUALITY(1.5f, 0.5f, 0.25f, 20);

        final float fullDetail, shell, outline;
        final int bakesPerSecond;

        Preset(float fullDetail, float shell, float outline, int bakesPerSecond) {
            this.fullDetail = fullDetail;
            this.shell = shell;
            this.outline = outline;
            this.bakesPerSecond = bakesPerSecond;
        }
    }

    private static Preset applied;

    //Called every tick: a newly picked preset writes its values into the settings, and changing one of those
    // afterwards makes it CUSTOM
    static void syncPreset() {
        Preset preset = client.preset.get();
        boolean picked = applied != null && preset != applied;
        applied = preset;
        if (preset == Preset.CUSTOM) return;
        if (picked) {
            client.fullDetail.set((double) preset.fullDetail);
            client.shell.set((double) preset.shell);
            client.outline.set((double) preset.outline);
            client.bakesPerSecond.set(preset.bakesPerSecond);
        } else if (client.fullDetail.getF() != preset.fullDetail || client.shell.getF() != preset.shell
                || client.outline.getF() != preset.outline || client.bakesPerSecond.get() != preset.bakesPerSecond) {
            client.preset.set(Preset.CUSTOM);
            applied = Preset.CUSTOM;
        }
    }

    //Per world (serverconfig/distanttrains-server.toml), only matters where the mod is on the server
    public static final class Server extends ConfigBase {
        public final ConfigGroup bake = group(0, "bakeCommand",
                "/distanttrains bake sends players the carriages of every train, so they can draw them in detail far away.");
        public final ConfigInt permission = i(0, 0, 4, "permissionLevel",
                "Permission level needed to use it. It only sends what a player could see by walking up to the trains.");
        public final ConfigInt perTick = i(2, 1, 32, "carriagesPerTick",
                "Carriages sent per player and tick. Lower spreads the work and traffic of big networks over more time.");

        @Override
        public String getName() {
            return "server";
        }
    }

    public static final class Client extends ConfigBase {
        public final ConfigGroup rendering = group(0, "rendering", "Distant trains");
        public final ConfigBool enabled = b(true, "enabled",
                "Draw Create trains beyond the render distance.");
        public final ConfigEnum<Preset> preset = e(Preset.CUSTOM, "performancePreset",
                "PERFORMANCE, BALANCED or QUALITY set the three detail level distances and bakesPerSecond below.",
                "Changing one of those afterwards switches back to CUSTOM.");
        public final ConfigBool tracks = !DistantTrains.IS_DEV_BUILD ? null : b(true, "tracks",
                "Draw Create's train tracks beyond the render distance, on the LOD mod's terrain.");
        public final ConfigFloat trackDetail = !DistantTrains.IS_DEV_BUILD ? null : f(4, 0.05f, 64, "trackFullDetailPixels",
                "Tracks with Create's own models while a block covers at least this many pixels, simple lines below that.");

        public final ConfigGroup levels = group(1, "detailLevels",
                "Detail levels of carriages you have seen up close before,",
                "switched by how many pixels one block covers on screen.");
        public final ConfigFloat fullDetail = f(3, 0.05f, 64, "fullDetailPixels",
                "Full detail (the carriage's real blocks) while a block covers at least this many pixels.");
        public final ConfigFloat shell = f(1, 0.05f, 64, "shellPixels",
                "Outer shell (real block shapes, one colour per block) while a block covers at least this many pixels.");
        public final ConfigFloat outline = f(0.5f, 0.01f, 64, "outlinePixels",
                "Textured outline (a few boxes with pictures of the outside) while a block covers at least this many pixels.");
        public final ConfigFloat box = f(4, 0, 256, "boxPixels",
                "Measured box while the carriage is at least this many pixels long, a dot below that.");
        public final ConfigFloat boxMinimum = f(1.5f, 0, 8, "boxMinimumPixels",
                "Measured boxes stay at least this many pixels wide and high, so far away trains don't flicker.");
        public final ConfigFloat hysteresis = f(1.15f, 1, 2, "hysteresis",
                "A carriage only switches detail level once it is this factor past the limit,",
                "so it doesn't flip back and forth right at it.");

        public final ConfigGroup markers = group(1, "markers",
                "Carriages never seen up close, and dots for far away carriages.");
        public final ConfigBool dots = b(true, "dots",
                "Show far away carriages as dots.");
        public final ConfigFloat dotSize = f(4, 1, 32, "dotPixels",
                "Size of the dots on screen in pixels.");
        public final ConfigBool unseenBoxes = b(true, "unseenBoxes",
                "Show carriages never seen up close as boxes in the style of Create's train map (otherwise as dots).");
        public final ConfigFloat unseenWidth = f(3.5f, 0.5f, 16, "unseenBoxWidth",
                "Width of those boxes in blocks.");
        public final ConfigFloat unseenHeight = f(4, 0.5f, 16, "unseenBoxHeight",
                "Height of those boxes in blocks.");
        public final ConfigFloat unseenOutline = f(1, 0, 8, "unseenBoxOutlinePixels",
                "Width of their outline on screen in pixels, 0 for none.");

        public final ConfigGroup motion = group(1, "motion",
                "How distant trains move between the position updates the server sends every 5 ticks.");
        public final ConfigFloat smoothing = f(1.5f, 1, 4, "smoothingDelay",
                "Far away trains are drawn this many updates in the past, so they keep moving smoothly when updates come late.");
        public final ConfigFloat handoverDelay = f(0.1f, 0, 0.5f, "handoverDelay",
                "Seconds trains are drawn in the past right before the real carriages take over.",
                "Match it to how far behind the real carriages appear.");
        public final ConfigFloat handoverDistance = f(128, 0, 1024, "handoverDistance",
                "Blocks before the real carriages' range over which a train goes from smoothingDelay to handoverDelay.");

        public final ConfigGroup lodMods = group(1, "lodMods",
                "Working together with LOD mods (Voxy, Distant Horizons).");
        public final ConfigBool lodFog = b(true, "lodFog",
                "Fade trains into the LOD mod's distance fog, like its terrain.");
        public final ConfigFloat depthBias = f(2, 0, 32, "depthBias",
                "Depth buffer steps far away trains are drawn closer to the camera.",
                "Higher stops them flickering into the ground, but lets them show through hills just in front of them.");

        public final ConfigGroup cache = group(1, "carriageCache",
                "Carriages seen up close are stored in .minecraft/distanttrains/carriages for their detail levels.");
        public final ConfigBool capture = b(true, "storeCarriages",
                "Store carriages you see up close. Without it, unknown carriages stay boxes.");
        public final ConfigInt bakesPerSecond = i(10, 1, 200, "bakesPerSecond",
                "Carriage models built per second. Higher fills in faster, lower costs less frame time,",
                "which matters most when joining a world while an LOD mod loads its terrain too.");
        public final ConfigInt keepMinutes = i(5, 1, 120, "keepLoadedMinutes",
                "Minutes a train's detailed model stays loaded while you don't look at it. Its simpler models stay three times as long.",
                "Higher means trains are there right away when you turn around, but takes more video memory.");
        public final ConfigInt keepDistance = i(512, 0, 16384, "keepLoadedDistance",
                "Loaded trains within this many blocks stay loaded however long you look away. 0 turns this off.");
        public final ConfigInt keepDays = i(60, 0, 3650, "deleteUnusedAfterDays",
                "Delete stored carriages of trains that haven't existed in any world you played in for this many days,",
                "so the folder doesn't keep trains that were taken apart. Checked when leaving a world. 0 keeps them forever.");

        public final ConfigGroup server = group(1, "server",
                "Helping a server that runs Create: Bluemap 3D Trackoverlay.");
        public final ConfigBool bakeForServer = b(true, "bakeModelsForServer",
                "Bake carriages the server asks for and send them back, so its BlueMap shows trains with their real blocks.",
                "The server sends the blocks, nobody has to be near the trains. Each one costs about as much as a model above.");

        @Override
        public String getName() {
            return "client";
        }
    }
}
