package io.github.energyice.trackoverlay;

import net.createmod.catnip.config.ConfigBase;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;

//Per world (serverconfig/bluemap_trackoverlay-server.toml), in Create's style: Catnip's ConfigBase, bundled with Create
@Mod.EventBusSubscriber(modid = TrackOverlay.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class TrackOverlayConfig {
    private static Server server;

    private TrackOverlayConfig() {}

    static Server server() {
        return server;
    }

    static void register(ModLoadingContext context) {
        server = new Server();
        server.specification = new ForgeConfigSpec.Builder().configure(builder -> {
            server.registerAll(builder);
            return server;
        }).getRight();
        context.registerConfig(ModConfig.Type.SERVER, server.specification);
    }

    @SubscribeEvent
    public static void onLoad(ModConfigEvent.Loading event) {
        if (server != null && server.specification == event.getConfig().getSpec()) server.onLoad();
    }

    @SubscribeEvent
    public static void onReload(ModConfigEvent.Reloading event) {
        if (server != null && server.specification == event.getConfig().getSpec()) server.onReload();
    }

    public static final class Server extends ConfigBase {
        public final ConfigGroup map = group(0, "map", "Create's tracks, trains and stations on BlueMap.");
        public final ConfigBool enabled = b(true, "enabled",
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

        public final ConfigGroup carriages = group(0, "carriages", "Carriages in the 3D views.");
        public final ConfigBool measureCarriages = b(true, "measureCarriages",
                "Size each carriage's box by its real blocks, measured once per carriage.",
                "Without it every carriage gets the same size.");
        public final ConfigInt measurePerTick = i(2, 1, 32, "carriagesMeasuredPerTick",
                "Carriages measured per tick, the first ones after a start take a moment each.");
        public final ConfigBool fullDetail = b(true, "fullDetail",
                "In BlueMap's high-detail area, draw carriages with their real blocks instead of boxes.",
                "Baked once per carriage by a player's client with Distant Trains, the way it draws them in game.");
        public final ConfigInt modelPermission = i(0, 0, 4, "modelPermissionLevel",
                "Permission level a player needs for the server to take carriage models from their client.",
                "Models show on the public map as sent: raise this if you don't trust every player with Distant Trains.");

        @Override
        public String getName() {
            return "server";
        }
    }
}
