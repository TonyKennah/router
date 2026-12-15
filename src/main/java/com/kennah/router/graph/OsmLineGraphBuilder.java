package com.kennah.router.graph;

import com.kennah.router.model.OsmModel.DirectedSegment;
import com.kennah.router.model.OsmModel.GeoPoint;
import com.kennah.router.model.OsmModel.HouseAddress;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.model.OsmModel.TransitionEdge;
import java.io.InputStream;
import java.util.*;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

public class OsmLineGraphBuilder {

    // Tuning constants to eliminate "ping-pong" routing
    private static final double STREET_SWITCH_PENALTY_SEC = 1200.0;
    private static final double SHARP_TURN_PENALTY_SEC = 15.0;

    private record RawWay(long id, List<Long> nodeRefs, Map<String, String> tags) {}

    private record TurnRestriction(long fromWayId, long viaNodeId, long toWayId, String type) {}

    public LineGraph build(InputStream osmXmlStream) throws Exception {
        Map<Long, GeoPoint> nodes = new HashMap<>();
        List<RawWay> rawWays = new ArrayList<>();
        List<TurnRestriction> restrictions = new ArrayList<>();

        parseXml(osmXmlStream, nodes, rawWays, restrictions);

        List<HouseAddress> addresses = new ArrayList<>();
        List<RawWay> roadWays = new ArrayList<>();
        Map<Long, Integer> nodeUsageCount = new HashMap<>();

        // 1. Classify Ways into Roads vs. Address Polygons, and count intersection nodes
        for (RawWay way : rawWays) {
            if (way.tags.containsKey("highway")) {
                roadWays.add(way);
                for (Long ref : way.nodeRefs) {
                    nodeUsageCount.merge(ref, 1, Integer::sum);
                }
            } else if (way.tags.containsKey("addr:housenumber")) {
                HouseAddress addr = buildHouseAddress(way.id, way.nodeRefs, way.tags, nodes);
                if (addr != null) {
                    addresses.add(addr);
                }
            }
        }

        // 2. Split roads at intersections into atomic DirectedSegments
        List<DirectedSegment> segments = new ArrayList<>();
        long segmentSeq = 1L;

        for (RawWay road : roadWays) {
            String streetName = road.tags.getOrDefault("name", "Unnamed Road (" + road.id + ")");
            String highwayType = road.tags.get("highway");
            String onewayTag = road.tags.getOrDefault("oneway", "no");
            double speedMps = estimateSpeedMps(highwayType);

            List<List<Long>> splitSubWays = splitAtIntersections(road.nodeRefs, nodeUsageCount);

            for (List<Long> subRefs : splitSubWays) {
                if (subRefs.size() < 2) {
                    continue;
                }

                // Handle reverse oneway="-1"
                if ("-1".equals(onewayTag)) {
                    List<Long> reversed = new ArrayList<>(subRefs);
                    Collections.reverse(reversed);
                    segments.add(createSegment(segmentSeq++, road.id, streetName, highwayType, reversed, nodes, speedMps, true));
                } else if ("yes".equalsIgnoreCase(onewayTag) || "true".equalsIgnoreCase(onewayTag) || "1".equals(onewayTag)) {
                    segments.add(createSegment(segmentSeq++, road.id, streetName, highwayType, subRefs, nodes, speedMps, true));
                } else {
                    // Two-way street: create both A -> B and B -> A directed segments
                    segments.add(createSegment(segmentSeq++, road.id, streetName, highwayType, subRefs, nodes, speedMps, false));

                    List<Long> reversed = new ArrayList<>(subRefs);
                    Collections.reverse(reversed);
                    segments.add(createSegment(segmentSeq++, road.id, streetName, highwayType, reversed, nodes, speedMps, false));
                }
            }
        }

        // 3. Build Line Graph Adjacency List (enforcing No-U-Turn & OSM Restrictions)
        Map<Long, List<TransitionEdge>> adjacencyList = buildTransitions(segments, restrictions);

        return new LineGraph(segments, adjacencyList, addresses);
    }

    private void parseXml(InputStream in, Map<Long, GeoPoint> nodes, List<RawWay> ways, List<TurnRestriction> restrictions) throws Exception {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        XMLStreamReader reader = factory.createXMLStreamReader(in);

        long currentId = -1;
        List<Long> currentRefs = null;
        Map<String, String> currentTags = null;

        // Relation state
        long fromWay = -1, viaNode = -1, toWay = -1;
        String currentElement = "";

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String name = reader.getLocalName();
                switch (name) {
                    case "node" -> {
                        currentElement = "node";
                        currentId = Long.parseLong(reader.getAttributeValue(null, "id"));
                        double lat = Double.parseDouble(reader.getAttributeValue(null, "lat"));
                        double lon = Double.parseDouble(reader.getAttributeValue(null, "lon"));
                        nodes.put(currentId, new GeoPoint(lat, lon));
                        currentTags = new HashMap<>();
                    }
                    case "way" -> {
                        currentElement = "way";
                        currentId = Long.parseLong(reader.getAttributeValue(null, "id"));
                        currentRefs = new ArrayList<>();
                        currentTags = new HashMap<>();
                    }
                    case "nd" -> {
                        if (currentRefs != null) {
                            currentRefs.add(Long.parseLong(reader.getAttributeValue(null, "ref")));
                        }
                    }
                    case "relation" -> {
                        currentElement = "relation";
                        fromWay = -1;
                        viaNode = -1;
                        toWay = -1;
                        currentTags = new HashMap<>();
                    }
                    case "member" -> {
                        if ("relation".equals(currentElement)) {
                            String role = reader.getAttributeValue(null, "role");
                            String type = reader.getAttributeValue(null, "type");
                            long ref = Long.parseLong(reader.getAttributeValue(null, "ref"));
                            if ("from".equals(role) && "way".equals(type)) {
                                fromWay = ref;
                            }
                            if ("via".equals(role) && "node".equals(type)) {
                                viaNode = ref;
                            }
                            if ("to".equals(role) && "way".equals(type)) {
                                toWay = ref;
                            }
                        }
                    }
                    case "tag" -> {
                        if (currentTags != null) {
                            currentTags.put(
                                    reader.getAttributeValue(null, "k"),
                                    reader.getAttributeValue(null, "v")
                            );
                        }
                    }
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String name = reader.getLocalName();
                if ("way".equals(name) && currentRefs != null) {
                    ways.add(new RawWay(currentId, currentRefs, currentTags));
                    currentRefs = null;
                } else if ("relation".equals(name) && currentTags != null) {
                    if ("restriction".equals(currentTags.get("type")) && fromWay != -1 && viaNode != -1 && toWay != -1) {
                        restrictions.add(new TurnRestriction(fromWay, viaNode, toWay, currentTags.getOrDefault("restriction", "")));
                    }
                }
            }
        }
    }

    private List<List<Long>> splitAtIntersections(List<Long> refs, Map<Long, Integer> nodeUsageCount) {
        List<List<Long>> result = new ArrayList<>();
        List<Long> current = new ArrayList<>();

        for (int i = 0; i < refs.size(); i++) {
            long nodeId = refs.get(i);
            current.add(nodeId);
            boolean isInternalNode = (i > 0 && i < refs.size() - 1);
            if (isInternalNode && nodeUsageCount.getOrDefault(nodeId, 0) > 1) {
                result.add(current);
                current = new ArrayList<>();
                current.add(nodeId);
            }
        }
        if (current.size() >= 2) {
            result.add(current);
        }
        return result;
    }

    private DirectedSegment createSegment(long segId, long wayId, String name, String highwayType,
            List<Long> refs, Map<Long, GeoPoint> nodes, double speedMps, boolean isOneWay) {
        List<GeoPoint> geom = new ArrayList<>(refs.size());
        double length = 0.0;
        for (int i = 0; i < refs.size(); i++) {
            GeoPoint pt = nodes.get(refs.get(i));
            geom.add(pt);
            if (i > 0) {
                length += geom.get(i - 1).distanceMetersTo(pt);
            }
        }
        double driveTime = Math.max(1.0, length / speedMps);
        return new DirectedSegment(segId, wayId, name, highwayType, refs.getFirst(), refs.getLast(), geom, length, driveTime, isOneWay);
    }

    private Map<Long, List<TransitionEdge>> buildTransitions(List<DirectedSegment> segments, List<TurnRestriction> restrictions) {
        Map<Long, List<DirectedSegment>> segmentsByStartNode = new HashMap<>();
        for (DirectedSegment seg : segments) {
            segmentsByStartNode.computeIfAbsent(seg.fromNodeId(), k -> new ArrayList<>()).add(seg);
        }

        Map<Long, List<TransitionEdge>> adj = new HashMap<>();

        for (DirectedSegment from : segments) {
            List<DirectedSegment> candidates = segmentsByStartNode.getOrDefault(from.toNodeId(), List.of());
            List<TransitionEdge> validEdges = new ArrayList<>();

            // Check if this is a dead-end cul-de-sac (only 1 candidate, which is the reverse of 'from')
            boolean isDeadEnd = (candidates.size() == 1 && candidates.getFirst().toNodeId() == from.fromNodeId());

            for (DirectedSegment to : candidates) {
// 1. Structural No-U-Turn Rule (unless forced by a dead-end cul-de-sac)
                boolean isUTurn = (from.fromNodeId() == to.toNodeId() && from.toNodeId() == to.fromNodeId());
                if (isUTurn && !isDeadEnd) {
                    continue;
                }
// 2. Explicit OSM Turn Restriction Check
                if (isExplicitlyForbidden(from, to, restrictions)) {
                    continue;
                }
// 3. Calculate Transition Cost (Anti-Ping-Pong Street Switch Penalty)
                boolean isStreetChange = !from.streetName().equalsIgnoreCase(to.streetName());
                double penalty = isStreetChange ? STREET_SWITCH_PENALTY_SEC : 0.0;
                if (isUTurn) {
                    penalty += SHARP_TURN_PENALTY_SEC * 2;
                }
                validEdges.add(new TransitionEdge(from.segmentId(), to.segmentId(), penalty, isStreetChange));
            }
            adj.put(from.segmentId(), validEdges);
        }
        return adj;
    }

    private boolean isExplicitlyForbidden(DirectedSegment from, DirectedSegment to, List<TurnRestriction> restrictions) {
        long viaNode = from.toNodeId();
        for (TurnRestriction r : restrictions) {
            if (r.viaNodeId() == viaNode && r.fromWayId() == from.osmWayId()) {
                if (r.type().startsWith("no_") && r.toWayId() == to.osmWayId()) {
                    return true;
                }
                if (r.type().startsWith("only_") && r.toWayId() != to.osmWayId()) {
                    return true;
                }
            }
        }
        return false;
    }

    private HouseAddress buildHouseAddress(long id, List<Long> refs, Map<String, String> tags, Map<Long, GeoPoint> nodes) {
        double sumLat = 0, sumLon = 0;
        int count = 0;
        int limit = (refs.size() > 1 && refs.getFirst().equals(refs.getLast())) ? refs.size() - 1 : refs.size();
        for (int i = 0; i < limit; i++) {
            GeoPoint pt = nodes.get(refs.get(i));
            if (pt != null) {
                sumLat += pt.lat();
                sumLon += pt.lon();
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        return new HouseAddress(
                id,
                tags.get("addr:housenumber"),
                tags.getOrDefault("addr:street", ""),
                new GeoPoint(sumLat / count, sumLon / count)
        );
    }

    private double estimateSpeedMps(String highwayType) {
        return switch (highwayType) {
            case "primary", "secondary" ->
                11.0;
            case "tertiary", "unclassified" ->
                8.9;
            case "residential" ->
                7.5;
            default ->
                5.0;
        };
    }
}
