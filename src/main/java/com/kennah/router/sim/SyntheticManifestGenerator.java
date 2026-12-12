package com.kennah.router.sim;

import com.kennah.router.model.OsmModel.*;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;

import java.util.*;

public class SyntheticManifestGenerator {

    /**
     * Generates a balanced manifest (e.g., 80 parcels across 20 real named streets)
     * by interpolating coordinates directly along parsed OSM road geometries.
     */
    public List<ParcelDrop> generateBalancedManifest(LineGraph graph, int totalParcels, int targetStreets, long seed) {
        Random rng = new Random(seed);

        // 1. Group unique physical ways by named residential/tertiary street
        Map<String, List<DirectedSegment>> segmentsByStreet = new LinkedHashMap<>();
        Set<Long> seenWays = new HashSet<>();

        for (DirectedSegment seg : graph.segments()) {
            if (seg.streetName().startsWith("Unnamed Road")) continue;
            if ("service".equals(seg.highwayType())) continue;
            if (!seenWays.add(seg.osmWayId())) continue; // Deduplicate opposing directions

            segmentsByStreet.computeIfAbsent(seg.streetName(), k -> new ArrayList<>()).add(seg);
        }

        List<String> streetNames = new ArrayList<>(segmentsByStreet.keySet());
        Collections.shuffle(streetNames, rng);

        int streetCount = Math.min(targetStreets, streetNames.size());
        List<String> selectedStreets = streetNames.subList(0, streetCount);

        List<ParcelDrop> manifest = new ArrayList<>(totalParcels);
        int parcelCounter = 1;

        for (int i = 0; i < totalParcels; i++) {
            String street = selectedStreets.get(i % streetCount);
            List<DirectedSegment> streetWays = segmentsByStreet.get(street);
            DirectedSegment chosenWay = streetWays.get(rng.nextInt(streetWays.size()));

            // Interpolate a realistic point along the street segment (between 15% and 85% of its length)
            double fraction = 0.15 + (0.70 * rng.nextDouble());
            GeoPoint dropPoint = interpolateAlong(chosenWay.geometry(), fraction);

            // Generate a realistic UK odd/even house number (e.g., 2..98)
            int houseNum = 2 + rng.nextInt(96);
            HouseAddress syntheticAddr = new HouseAddress(
                100_000L + parcelCounter,
                String.valueOf(houseNum),
                street,
                dropPoint
            );

            manifest.add(new ParcelDrop(String.format("RM-%03d", parcelCounter++), syntheticAddr));
        }

        return manifest;
    }

    private GeoPoint interpolateAlong(List<GeoPoint> polyline, double fraction) {
        if (polyline.size() == 1) return polyline.getFirst();
        int idx = Math.min((int) (fraction * (polyline.size() - 1)), polyline.size() - 2);
        double localT = (fraction * (polyline.size() - 1)) - idx;

        GeoPoint a = polyline.get(idx);
        GeoPoint b = polyline.get(idx + 1);
        double lat = a.lat() + localT * (b.lat() - a.lat());
        double lon = a.lon() + localT * (b.lon() - a.lon());
        return new GeoPoint(lat, lon);
    }
}
