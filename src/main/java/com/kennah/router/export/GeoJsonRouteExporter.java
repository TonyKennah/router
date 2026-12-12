package com.kennah.router.export;

import com.kennah.router.model.OsmModel.*;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

public class GeoJsonRouteExporter {

    /**
     * Exports the full legal driving polyline (following exact road geometry, one-ways,
     * and zero U-turns) plus numbered stop markers to a standard RFC 7946 GeoJSON file.
     */
    public void exportOptimizedRoute(LineGraph graph, List<DeliveryCluster> orderedStops, Path outputFile) throws IOException {
        if (orderedStops.isEmpty()) return;

        Map<Long, DirectedSegment> segMap = new HashMap<>();
        for (DirectedSegment seg : graph.segments()) {
            segMap.put(seg.segmentId(), seg);
        }

        // 1. Reconstruct the exact street-by-street driving path across the Line Graph
        List<GeoPoint> fullDrivingPath = new ArrayList<>();
        for (int i = 0; i < orderedStops.size(); i++) {
            DirectedSegment currentSeg = orderedStops.get(i).segment();

            if (i == 0) {
                fullDrivingPath.addAll(currentSeg.geometry());
            } else {
                DirectedSegment prevSeg = orderedStops.get(i - 1).segment();
                List<DirectedSegment> pathSegments = findShortestSegmentPath(prevSeg.segmentId(), currentSeg.segmentId(), graph, segMap);

                // Skip index 0 (prevSeg) since it's already added, append connecting streets + currentSeg
                for (int s = 1; s < pathSegments.size(); s++) {
                    List<GeoPoint> geom = pathSegments.get(s).geometry();
                    // Avoid duplicate vertex where segments meet at an intersection
                    if (!fullDrivingPath.isEmpty() && !geom.isEmpty() && fullDrivingPath.getLast().equals(geom.getFirst())) {
                        fullDrivingPath.addAll(geom.subList(1, geom.size()));
                    } else {
                        fullDrivingPath.addAll(geom);
                    }
                }
            }
        }

        // 2. Build GeoJSON FeatureCollection (Route LineString + Numbered Stop Points)
        StringBuilder json = new StringBuilder();
        json.append("{\n  \"type\": \"FeatureCollection\",\n  \"features\": [\n");

        // Feature 1: The continuous legal driving path
        json.append("    {\n");
        json.append("      \"type\": \"Feature\",\n");
        json.append("      \"properties\": {\n");
        json.append("        \"name\": \"Royal Mail Optimized Route (No U-Turns)\",\n");
        json.append("        \"stroke\": \"#005eb8\",\n");
        json.append("        \"stroke-width\": 4,\n");
        json.append("        \"stroke-opacity\": 0.85\n");
        json.append("      },\n");
        json.append("      \"geometry\": {\n");
        json.append("        \"type\": \"LineString\",\n");
        json.append("        \"coordinates\": [\n");

        for (int i = 0; i < fullDrivingPath.size(); i++) {
            GeoPoint pt = fullDrivingPath.get(i);
            // GeoJSON strictly uses [longitude, latitude] order
            json.append(String.format(Locale.US, "          [%.7f, %.7f]%s\n",
                pt.lon(), pt.lat(), (i < fullDrivingPath.size() - 1) ? "," : ""));
        }
        json.append("        ]\n      }\n    }");

        // Features 2..N: Numbered Stop Pins for each street cluster
        for (int i = 0; i < orderedStops.size(); i++) {
            DeliveryCluster cluster = orderedStops.get(i);
            List<GeoPoint> geom = cluster.segment().geometry();
            GeoPoint midpoint = geom.get(geom.size() / 2);

            String houseNos = cluster.drops().stream()
                .map(d -> d.address().houseNumber())
                .distinct()
                .collect(Collectors.joining(", "));

            json.append(",\n    {\n");
            json.append("      \"type\": \"Feature\",\n");
            json.append("      \"properties\": {\n");
            json.append(String.format("        \"stopNumber\": %d,\n", i + 1));
            json.append(String.format("        \"street\": \"%s\",\n", escapeJson(cluster.segment().streetName())));
            json.append(String.format("        \"parcels\": %d,\n", cluster.drops().size()));
            json.append(String.format("        \"houseNumbers\": \"%s\",\n", escapeJson(houseNos)));
            json.append(String.format("        \"oneWay\": %b,\n", cluster.segment().isOneWay()));
            json.append("        \"marker-color\": \"#d40511\",\n");
            json.append("        \"marker-size\": \"medium\",\n");
            json.append(String.format("        \"marker-symbol\": \"%d\"\n", (i + 1) % 10));
            json.append("      },\n");
            json.append("      \"geometry\": {\n");
            json.append("        \"type\": \"Point\",\n");
            json.append(String.format(Locale.US, "        \"coordinates\": [%.7f, %.7f]\n", midpoint.lon(), midpoint.lat()));
            json.append("      }\n    }");
        }

        json.append("\n  ]\n}\n");

        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        Files.writeString(outputFile, json.toString());
    }

    /**
     * Exports the naive straight-line zig-zag baseline so you can visually compare
     * the spiderweb effect side-by-side against the optimized Line-Graph route.
     */
    public void exportNaiveSpiderweb(List<ParcelDrop> naiveOrderedParcels, Path outputFile) throws IOException {
        if (naiveOrderedParcels.isEmpty()) return;

        StringBuilder json = new StringBuilder();
        json.append("{\n  \"type\": \"FeatureCollection\",\n  \"features\": [\n    {\n");
        json.append("      \"type\": \"Feature\",\n");
        json.append("      \"properties\": {\n");
        json.append("        \"name\": \"Naive Greedy Baseline (Ping-Pong Spiderweb)\",\n");
        json.append("        \"stroke\": \"#e60000\",\n");
        json.append("        \"stroke-width\": 2,\n");
        json.append("        \"stroke-opacity\": 0.65\n");
        json.append("      },\n");
        json.append("      \"geometry\": {\n");
        json.append("        \"type\": \"LineString\",\n");
        json.append("        \"coordinates\": [\n");

        for (int i = 0; i < naiveOrderedParcels.size(); i++) {
            GeoPoint pt = naiveOrderedParcels.get(i).address().centroid();
            json.append(String.format(Locale.US, "          [%.7f, %.7f]%s\n",
                pt.lon(), pt.lat(), (i < naiveOrderedParcels.size() - 1) ? "," : ""));
        }
        json.append("        ]\n      }\n    }\n  ]\n}\n");

        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        Files.writeString(outputFile, json.toString());
    }

    private List<DirectedSegment> findShortestSegmentPath(long startSegId, long targetSegId, LineGraph graph, Map<Long, DirectedSegment> segMap) {
        if (startSegId == targetSegId) {
            return List.of(segMap.get(startSegId));
        }

        record State(long segId, double cost) {}
        PriorityQueue<State> pq = new PriorityQueue<>(Comparator.comparingDouble(State::cost));
        Map<Long, Double> bestCost = new HashMap<>();
        Map<Long, Long> parent = new HashMap<>();

        bestCost.put(startSegId, 0.0);
        pq.add(new State(startSegId, 0.0));

        while (!pq.isEmpty()) {
            State curr = pq.poll();
            if (curr.segId == targetSegId) break;
            if (curr.cost > bestCost.getOrDefault(curr.segId, Double.MAX_VALUE)) continue;

            for (TransitionEdge edge : graph.adjacencyList().getOrDefault(curr.segId, List.of())) {
                DirectedSegment nextSeg = segMap.get(edge.toSegmentId());
                if (nextSeg == null) continue;

                double newCost = curr.cost + edge.transitionSeconds() + nextSeg.baseDriveSeconds();
                if (newCost < bestCost.getOrDefault(nextSeg.segmentId(), Double.MAX_VALUE)) {
                    bestCost.put(nextSeg.segmentId(), newCost);
                    parent.put(nextSeg.segmentId(), curr.segId);
                    pq.add(new State(nextSeg.segmentId(), newCost));
                }
            }
        }

        LinkedList<DirectedSegment> path = new LinkedList<>();
        Long step = targetSegId;
        while (step != null) {
            DirectedSegment seg = segMap.get(step);
            if (seg != null) path.addFirst(seg);
            if (step == startSegId) break;
            step = parent.get(step);
        }
        return path;
    }

    private String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
