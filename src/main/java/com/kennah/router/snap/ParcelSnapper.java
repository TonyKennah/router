package com.kennah.router.snap;

import com.kennah.router.model.OsmModel.*;

import java.util.*;

public class ParcelSnapper {

    private static final double PARK_OVERHEAD_SEC = 25.0;
    private static final double PER_PARCEL_DROP_SEC = 35.0;
    private static final double MAX_SNAP_DISTANCE_METERS = 45.0;

    public record ParcelDrop(String parcelId, HouseAddress address) {}

    public record DeliveryCluster(
        int clusterIndex,
        DirectedSegment segment,
        List<ParcelDrop> drops,
        double totalServiceSeconds
    ) {}

    public List<DeliveryCluster> snapAndCluster(LineGraph graph, List<ParcelDrop> parcels) {
        // Group by normalized street name so multi-way roads never split into separate visits
        Map<String, List<ParcelDrop>> groupedByStreet = new LinkedHashMap<>();
        Map<String, DirectedSegment> preferredSegmentByStreet = new HashMap<>();

        // Only snap parcels to named drivable streets (ignore back-alleys/service bays)
        List<DirectedSegment> snappableSegments = graph.segments().stream()
            .filter(s -> !"service".equals(s.highwayType()))
            .toList();

        for (ParcelDrop parcel : parcels) {
            DirectedSegment bestSegment = findBestSegment(parcel.address(), snappableSegments);
            if (bestSegment != null) {
                String streetKey = bestSegment.streetName().trim().toLowerCase();
                if (streetKey.isEmpty()) {
                    streetKey = "way-" + bestSegment.osmWayId();
                }
                groupedByStreet.computeIfAbsent(streetKey, k -> new ArrayList<>()).add(parcel);
                preferredSegmentByStreet.putIfAbsent(streetKey, bestSegment);
            }
        }

        List<DeliveryCluster> clusters = new ArrayList<>();
        int idx = 0;
        for (Map.Entry<String, List<ParcelDrop>> entry : groupedByStreet.entrySet()) {
            DirectedSegment seg = preferredSegmentByStreet.get(entry.getKey());
            List<ParcelDrop> drops = entry.getValue();
            drops.sort(Comparator.comparingInt(d -> extractHouseNumber(d.address().houseNumber())));
            double serviceTime = PARK_OVERHEAD_SEC + (drops.size() * PER_PARCEL_DROP_SEC);
            clusters.add(new DeliveryCluster(idx++, seg, drops, serviceTime));
        }
        return clusters;
    }

    private int extractHouseNumber(String houseNumber) {
        if (houseNumber == null) return Integer.MAX_VALUE;
        int num = 0;
        boolean found = false;
        for (int i = 0; i < houseNumber.length(); i++) {
            char c = houseNumber.charAt(i);
            if (c >= '0' && c <= '9') {
                num = num * 10 + (c - '0');
                found = true;
            } else if (found) {
                break;
            }
        }
        return found ? num : Integer.MAX_VALUE;
    }

    private DirectedSegment findBestSegment(HouseAddress addr, List<DirectedSegment> segments) {
        DirectedSegment bestNameMatch = null;
        double bestNameDist = Double.MAX_VALUE;

        DirectedSegment bestAnyMatch = null;
        double bestAnyDist = Double.MAX_VALUE;

        String targetStreet = addr.streetName().trim().toLowerCase();

        for (DirectedSegment seg : segments) {
            double dist = distanceToPolylineMeters(addr.centroid(), seg.geometry());

            if (!targetStreet.isEmpty() && seg.streetName().trim().equalsIgnoreCase(targetStreet)) {
                if (dist < bestNameDist) {
                    bestNameDist = dist;
                    bestNameMatch = seg;
                }
            }
            if (dist < bestAnyDist) {
                bestAnyDist = dist;
                bestAnyMatch = seg;
            }
        }

        if (bestNameMatch != null && bestNameDist <= MAX_SNAP_DISTANCE_METERS) {
            return bestNameMatch;
        }
        return (bestAnyDist <= MAX_SNAP_DISTANCE_METERS) ? bestAnyMatch : null;
    }

    private double distanceToPolylineMeters(GeoPoint p, List<GeoPoint> polyline) {
        double minDist = Double.MAX_VALUE;
        for (int i = 0; i < polyline.size() - 1; i++) {
            double d = pointToSegmentDistanceMeters(p, polyline.get(i), polyline.get(i + 1));
            if (d < minDist) minDist = d;
        }
        return minDist;
    }

    // Equirectangular local projection for accurate sub-100m UK perpendicular distance
    private double pointToSegmentDistanceMeters(GeoPoint p, GeoPoint a, GeoPoint b) {
        double latScale = 111320.0;
        double lonScale = 111320.0 * Math.cos(Math.toRadians(p.lat()));

        double px = (p.lon() - a.lon()) * lonScale;
        double py = (p.lat() - a.lat()) * latScale;
        double bx = (b.lon() - a.lon()) * lonScale;
        double by = (b.lat() - a.lat()) * latScale;

        double lenSq = bx * bx + by * by;
        double t = (lenSq == 0.0) ? 0.0 : Math.max(0.0, Math.min(1.0, (px * bx + py * by) / lenSq));
        double projX = t * bx;
        double projY = t * by;

        return Math.hypot(px - projX, py - projY);
    }
}
