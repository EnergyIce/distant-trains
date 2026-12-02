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

    //Per world (serverconfig/distanttrains-server.toml), only matters where the mod is on the server
    public static final class Server extends ConfigBase {
        public final ConfigGroup bake = group(0, "bakeCommand",
                "/distanttrains bake sends players the carriages of every train, so they can draw them in detail far away.");
        public final ConfigInt permission = i(0, 0, 4, "permissionLevel",
                "Permission level needed to use it. It only sends what a player could see by walking up to the trains.");
        public final ConfigInt perTick = i(2, 1, 32, "carriagesPerTick",
                "Carriages sent per player and tick. Lower spreads the work and traffic of big networks over more time.");

        public final ConfigGroup bluemap = group(0, "bluemap",
                "Create's tracks, trains and stations on BlueMap. Only active when BlueMap is installed on the server.");
        public final ConfigBool bluemapEnabled = b(true, "enabled",
                "Show tracks, trains and stations on BlueMap.");
        public final ConfigBool flatView = b(true, "flatView",
                "In BlueMap's flat view: tracks and trains in the style of Create's train map.");
        public final ConfigBool view3d = b(true, "view3d",
                "In BlueMap's 3D views: tracks as white bars and trains as boxes in their map colour.");
        public final ConfigBool stations = b(true, "stations",
                "Station markers with their name.");
        public final ConfigInt trainTicks = i(20, 1, 200, "trainUpdateTicks",
                "Ticks between train position updates for the map.");
        public final ConfigInt trackTicks = i(100, 20, 6000, "trackCheckTicks",
                "Ticks between checks whether the track network changed.");
        public final ConfigFloat curveSpacing = f(1, 0.25f, 8, "curveSampleSpacing",
                "Blocks between points along curved track. Lower is smoother and bigger.");
        public final ConfigFloat trackWidth = f(2, 0.25f, 8, "trackWidth",
                "Width of the track bars in the 3D views, in blocks.");
        public final ConfigFloat trackHeight = f(0.5f, 0.05f, 4, "trackHeight",
                "Height of the track bars in the 3D views, in blocks.");
        public final ConfigBool measureCarriages = b(true, "measureCarriages",
                "Size each carriage's box in the 3D views by its real blocks, measured once per carriage.",
                "Without it every carriage gets the same size.");
        public final ConfigInt measurePerTick = i(2, 1, 32, "carriagesMeasuredPerTick",
                "Carriages measured per tick, the first ones after a start take a moment each.");
        public final ConfigBool fullDetail = b(true, "fullDetail",
                "In BlueMap's high-detail area of the 3D views, draw carriages with their real blocks instead of boxes.",
                "Baked once per carriage by a player's client with Distant Trains, the way it draws them in game.");
        public final ConfigInt modelPermission = i(0, 0, 4, "modelPermissionLevel",
                "Permission level a player needs for the server to take carriage models from their client.",
                "Models show on the public map as sent: raise this if you don't trust every player with the mod.");

        @Override
        public String getName() {
            return "server";
        }
    }

    public static final class Client extends ConfigBase {
        public final ConfigGroup rendering = group(0, "rendering", "Distant trains");
        public final ConfigBool enabled = b(true, "enabled",
                "Draw Create trains beyond the render distance.");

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
                "Working together with LOD mods (Voxy).");
        public final ConfigBool lodFog = b(true, "lodFog",
                "Fade trains into the LOD mod's distance fog, like its terrain.");
        public final ConfigBool lodRange = b(true, "limitToLodRange",
                "Hide trains past the LOD mod's render distance, where there is no terrain to put them on.");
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

        public final ConfigGroup server = group(1, "server",
                "Helping a server that runs Distant Trains with BlueMap.");
        public final ConfigBool bakeForServer = b(true, "bakeModelsForServer",
                "Bake carriages the server asks for and send them back, so its BlueMap shows trains with their real blocks.",
                "The server sends the blocks, nobody has to be near the trains. Each one costs about as much as a model above.");

        @Override
        public String getName() {
            return "client";
        }
    }
}
