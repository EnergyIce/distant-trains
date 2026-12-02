package io.github.energyice.distanttrains.bluemap;

import com.simibubi.create.Create;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.EdgePointType;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.station.GlobalStation;
import io.github.energyice.distanttrains.MapColours;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

//Create's railways as plain data for the map, keyed by dimension id. Read on the server thread, the records are
// immutable so the writer thread can take them from there.
final class RailwayData {
    //A run of track without junctions. points/normals: xyz per point, at rail level; normals null when all point up.
    record Path(double[] points, double[] normals) {}

    //rotation: which of Create's 8 station arrows its map shows (TrainMapManager.drawPoints)
    record Station(String id, String name, double x, double y, double z, int rotation) {}

    //anchors: leading xyz, trailing xyz (Create's bogey pivots, as its train map gets them). spacing: Create's
    // bogeySpacing. bounds: measured along0, along1, across0, across1, up0, up1 from the middle of the anchors, or null.
    record Carriage(double[] anchors, int spacing, float[] bounds) {}

    //colour: map colour index. signal: waiting at a signal, Create's map shows a sign for it. info: the lines of
    // Create's train map tooltip.
    record Train(String id, String name, int colour, boolean derailed, boolean backwards, boolean signal,
                 List<Info> info, List<Carriage> carriages) {}

    //One line about a train and its role: name, detail, station or warning
    record Info(String text, String role) {}

    record Live(List<Train> trains, List<Station> stations) {}

    private RailwayData() {}

    //Changes whenever the track networks do, cheap enough to check every few seconds
    static long trackSignature() {
        long signature = 1;
        for (TrackGraph graph : Create.RAILWAYS.trackNetworks.values()) {
            long g = graph.id.hashCode();
            g = g * 31 + graph.getChecksum();
            g = g * 31 + graph.getNodes().size();
            int edges = 0;
            for (TrackNodeLocation location : graph.getNodes()) {
                var connections = graph.getConnectionsFrom(graph.locateNode(location));
                if (connections != null) edges += connections.size();
            }
            g = g * 31 + edges;
            //Order independent: networks come in no particular order
            signature += g * 0x9E3779B97F4A7C15L;
        }
        return signature;
    }

    //Every network as runs of track; curves sampled every `spacing` blocks
    static Map<String, List<Path>> tracks(double spacing) {
        Map<String, List<Path>> byDimension = new HashMap<>();
        for (TrackGraph graph : Create.RAILWAYS.trackNetworks.values()) {
            //Each edge once (the graph stores both directions), and which edges meet at each node
            Map<TrackNode, List<TrackEdge>> adjacency = new IdentityHashMap<>();
            List<TrackEdge> edges = new ArrayList<>();
            for (TrackNodeLocation location : graph.getNodes()) {
                TrackNode node = graph.locateNode(location);
                var connections = node == null ? null : graph.getConnectionsFrom(node);
                if (connections == null) continue;
                for (var entry : connections.entrySet()) {
                    TrackEdge edge = entry.getValue();
                    if (edge.isInterDimensional() || node.getNetId() >= entry.getKey().getNetId()) continue;
                    edges.add(edge);
                    adjacency.computeIfAbsent(edge.node1, n -> new ArrayList<>()).add(edge);
                    adjacency.computeIfAbsent(edge.node2, n -> new ArrayList<>()).add(edge);
                }
            }

            //Edges joined into runs up to the next junction or end
            Set<TrackEdge> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            for (TrackEdge start : edges) {
                if (!visited.add(start)) continue;
                Deque<Oriented> run = new ArrayDeque<>();
                run.add(new Oriented(start, false));
                extend(run, start.node2, start, adjacency, visited, true);
                extend(run, start.node1, start, adjacency, visited, false);
                Path path = sample(graph, run, spacing);
                if (path != null) byDimension.computeIfAbsent(dimension(start.node1), d -> new ArrayList<>()).add(path);
            }
        }
        return byDimension;
    }

    //An edge and whether the run goes along it from node2 to node1
    private record Oriented(TrackEdge edge, boolean reversed) {}

    private static void extend(Deque<Oriented> run, TrackNode at, TrackEdge previous, Map<TrackNode, List<TrackEdge>> adjacency,
                               Set<TrackEdge> visited, boolean forward) {
        while (true) {
            List<TrackEdge> here = adjacency.get(at);
            //A dead end or a junction ends the run
            if (here == null || here.size() != 2) return;
            TrackEdge next = here.get(0) == previous ? here.get(1) : here.get(0);
            //Loop closed
            if (!visited.add(next)) return;
            boolean startsHere = next.node1 == at;
            if (forward) run.addLast(new Oriented(next, !startsHere));
            else run.addFirst(new Oriented(next, startsHere));
            at = startsHere ? next.node2 : next.node1;
            previous = next;
        }
    }

    private static Path sample(TrackGraph graph, Deque<Oriented> run, double spacing) {
        List<Vec3> points = new ArrayList<>(), normals = new ArrayList<>();
        boolean tilted = false;
        for (Oriented o : run) {
            TrackEdge edge = o.edge();
            int segments = edge.isTurn() ? Math.max(2, (int) Math.ceil(edge.getLength() / spacing)) : 1;
            //The first point is the previous edge's last
            for (int i = points.isEmpty() ? 0 : 1; i <= segments; i++) {
                double t = (double) i / segments;
                if (o.reversed()) t = 1 - t;
                points.add(edge.getPosition(graph, t));
                Vec3 normal = edge.getNormal(graph, t);
                if (normal == null) normal = new Vec3(0, 1, 0);
                tilted |= normal.y < 0.9999;
                normals.add(normal);
            }
        }
        return points.size() < 2 ? null : new Path(flatten(points), tilted ? flatten(normals) : null);
    }

    //Trains and stations right now. bounds: the measured carriages (null for none).
    static Map<String, Live> live(MinecraftServer server, CarriageBounds bounds) {
        Map<String, List<Train>> trains = new HashMap<>();
        for (var train : Create.RAILWAYS.trains.values()) {
            if (train.invalid) continue;
            String dimension = null;
            List<Carriage> carriages = new ArrayList<>();
            for (int i = 0; i < train.carriages.size(); i++) {
                var carriage = train.carriages.get(i);
                var anchors = anchors(train, carriage);
                if (anchors == null) continue;
                //A train going through a portal: the part on the other side is left out
                if (dimension == null) dimension = anchors.dimension();
                if (!anchors.dimension().equals(dimension)) continue;
                carriages.add(new Carriage(anchors.xyz(), carriage.bogeySpacing, bounds == null ? null : bounds.get(train, i)));
            }
            if (dimension == null) continue;
            List<Info> info = new ArrayList<>();
            boolean signal = TrainInfo.lines(server, train, info);
            trains.computeIfAbsent(dimension, d -> new ArrayList<>()).add(new Train(train.id.toString(),
                    train.name == null ? "Train" : train.name.getString(), MapColours.index(train.mapColorIndex),
                    train.derailed, train.currentlyBackwards, signal, List.copyOf(info), List.copyOf(carriages)));
        }

        Map<String, List<Station>> stations = new HashMap<>();
        for (TrackGraph graph : Create.RAILWAYS.trackNetworks.values()) {
            for (GlobalStation station : graph.getPoints(EdgePointType.STATION)) {
                if (station.edgeLocation == null) continue;
                TrackNode n1 = graph.locateNode(station.edgeLocation.getFirst());
                TrackNode n2 = graph.locateNode(station.edgeLocation.getSecond());
                var connections = n1 == null || n2 == null ? null : graph.getConnectionsFrom(n1);
                TrackEdge edge = connections == null ? null : connections.get(n2);
                if (edge == null) continue;
                double length = edge.getLength();
                double t = length <= 0 ? 0 : station.getLocationOn(edge) / length;
                Vec3 pos = edge.getPosition(graph, t);
                //Like Create's map: the track's direction, turned round for stations facing the other way
                Vec3 direction = edge.getDirectionAt(t).normalize();
                double angle = Math.atan2(direction.z, direction.x) * 57.2958 + 90 + (station.isPrimary(n1) ? 180 : 0);
                int rotation = Math.floorMod((int) Math.floor(0.5 + angle / 45), 8);
                stations.computeIfAbsent(dimension(n1), d -> new ArrayList<>())
                        .add(new Station(station.id.toString(), station.name, pos.x, pos.y, pos.z, rotation));
            }
        }

        Map<String, Live> result = new HashMap<>();
        Set<String> dimensions = new java.util.HashSet<>(trains.keySet());
        dimensions.addAll(stations.keySet());
        for (String dimension : dimensions) {
            result.put(dimension, new Live(List.copyOf(trains.getOrDefault(dimension, List.of())),
                    List.copyOf(stations.getOrDefault(dimension, List.of()))));
        }
        return result;
    }

    private record Anchors(String dimension, double[] xyz) {}

    //Like Create's train map: the travelling points on the graph, or the last anchors of a derailed train
    private static Anchors anchors(com.simibubi.create.content.trains.entity.Train train,
                                   com.simibubi.create.content.trains.entity.Carriage carriage) {
        if (train.graph == null) {
            var present = carriage.anyAvailableDimensionalCarriage();
            if (present == null || carriage.presentInMultipleDimensions()) return null;
            var anchors = present.getSecond().rotationAnchors;
            if (anchors.getFirst() == null || anchors.getSecond() == null) return null;
            return new Anchors(present.getFirst().location().toString(), xyz(anchors.getFirst(), anchors.getSecond()));
        }
        TravellingPoint leading = carriage.getLeadingPoint(), trailing = carriage.getTrailingPoint();
        if (leading.edge == null || trailing.edge == null || leading.node1 == null) return null;
        if (leading.edge.isInterDimensional() || trailing.edge.isInterDimensional()) return null;
        return new Anchors(dimension(leading.node1), xyz(leading.getPosition(train.graph), trailing.getPosition(train.graph)));
    }

    private static String dimension(TrackNode node) {
        ResourceKey<Level> dimension = node.getLocation().getDimension();
        return dimension == null ? Level.OVERWORLD.location().toString() : dimension.location().toString();
    }

    private static double[] xyz(Vec3 a, Vec3 b) {
        return new double[]{a.x, a.y, a.z, b.x, b.y, b.z};
    }

    private static double[] flatten(List<Vec3> list) {
        double[] out = new double[list.size() * 3];
        for (int i = 0; i < list.size(); i++) {
            out[i * 3] = list.get(i).x;
            out[i * 3 + 1] = list.get(i).y;
            out[i * 3 + 2] = list.get(i).z;
        }
        return out;
    }
}
