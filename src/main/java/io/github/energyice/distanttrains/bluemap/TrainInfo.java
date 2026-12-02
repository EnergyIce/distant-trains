package io.github.energyice.distanttrains.bluemap;

import com.mojang.authlib.GameProfile;
import com.simibubi.create.Create;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.graph.EdgePointType;
import com.simibubi.create.content.trains.signal.SignalBlock;
import com.simibubi.create.content.trains.signal.SignalBoundary;
import net.minecraft.locale.Language;
import net.minecraft.server.MinecraftServer;

import java.util.List;
import java.util.UUID;

//What Create's own train map tells about a train (TrainMapSync.createEntry and TrainMapManager.listTrainDetails):
// name, owner, what's wrong, where it's going, why it waits. Same lines in the same order, each with the role
// Create gives it through its colour; the web app shows them in BlueMap's style.
final class TrainInfo {
    private static final String NAME = "name", DETAIL = "detail", STATION = "station", WARNING = "warning";

    private TrainInfo() {}

    //Adds the lines; true if the train waits at a signal (the map shows Create's signal sign then)
    static boolean lines(MinecraftServer server, Train train, List<RailwayData.Info> lines) {
        lines.add(new RailwayData.Info(train.name == null ? "Train" : train.name.getString(), NAME));
        String owner = ownerName(server, train.owner);
        if (!owner.isBlank()) lines.add(line("create.train_map.train_owned_by", "by %1$s", DETAIL, owner));

        if (train.derailed) {
            lines.add(line("create.train_map.derailed", " <!> Derailed", WARNING));
            return false;
        }
        boolean stopped = Math.abs(train.speed) < 0.05;
        var runtime = train.runtime;
        boolean scheduled = runtime.getSchedule() != null;
        if (scheduled && stopped) {
            if (runtime.paused) {
                lines.add(line("create.train_map.schedule_interrupted", " <!> Schedule Interrupted", WARNING));
                return false;
            }
            if (train.status.conductor) {
                lines.add(line("create.train_map.conductor_missing", " <!> Conductor Missing", WARNING));
                return false;
            }
            if (train.status.navigation) {
                lines.add(line("create.train_map.navigation_failed", " <!> Navigation Failed", WARNING));
                return false;
            }
        }
        if ((!scheduled || runtime.paused) && train.speed != 0) {
            lines.add(line("create.train_map.player_controlled", " -> Controlled by Player", DETAIL));
        }

        var current = train.getCurrentStation();
        var navigation = train.navigation;
        if (current != null) {
            lines.add(line("create.train_map.train_at_station", " >| %1$s", STATION, current.name));
        } else if (navigation != null && navigation.destination != null && !runtime.paused) {
            lines.add(line("create.train_map.train_moving_to_station", " >> %1$s (%2$sm)", STATION, navigation.destination.name,
                    Math.max(0, (int) Math.floor(navigation.distanceToDestination))));
        }

        boolean signal = false;
        if (stopped && navigation != null && navigation.waitingForSignal != null && train.graph != null) {
            boolean side = navigation.waitingForSignal.getSecond();
            SignalBoundary boundary = train.graph.getPoint(EdgePointType.SIGNAL, navigation.waitingForSignal.getFirst());
            if (boundary != null) {
                signal = true;
                lines.add(line("create.train_map.waiting_at_signal", " Waiting at Signal", WARNING));
                if (boundary.isForcedRed(side)) {
                    lines.add(line("create.train_map.redstone_powered", "  Redstone Powered", DETAIL));
                } else {
                    Train other = null;
                    var group = Create.RAILWAYS.signalEdgeGroups.get(boundary.groups.get(side));
                    if (group != null) {
                        for (Train candidate : group.trains) {
                            if (candidate != train) {
                                other = candidate;
                                break;
                            }
                        }
                    }
                    if (other != null) {
                        lines.add(line("create.train_map.for_other_train", "  for %1$s", DETAIL, other.name.getString()));
                    } else if (boundary.types.get(side) == SignalBlock.SignalType.CROSS_SIGNAL) {
                        lines.add(line("create.train_map.cannot_traverse_section", "  Cannot fully traverse", DETAIL));
                    } else {
                        lines.add(line("create.train_map.section_reserved", "  Section reserved", DETAIL));
                    }
                }
            }
        }

        if (train.fuelTicks > 0 && !stopped) lines.add(line("create.train_map.fuel_boosted", " Fuel boosted ✔", STATION));
        return signal;
    }

    //Create's text in the server's language, English if the server has no translations loaded
    private static RailwayData.Info line(String key, String english, String role, Object... arguments) {
        String format = Language.getInstance().getOrDefault(key, english);
        String text;
        try {
            text = String.format(format, arguments);
        } catch (RuntimeException e) {
            text = String.format(english, arguments);
        }
        //Create indents its lines and marks them with symbols for its own tooltip
        return new RailwayData.Info(text.strip(), role);
    }

    //Online players by their current name, others from the server's name cache
    private static String ownerName(MinecraftServer server, UUID owner) {
        if (owner == null) return "";
        var player = server.getPlayerList().getPlayer(owner);
        if (player != null) return player.getGameProfile().getName();
        var cache = server.getProfileCache();
        return cache == null ? "" : cache.get(owner).map(GameProfile::getName).orElse("");
    }
}
