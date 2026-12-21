package com.kennah.router.utils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.kennah.router.model.OsmModel;
import com.kennah.router.model.OsmModel.HouseAddress;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.RouteServer.GeoPoint;


public class AddressResolver    {

    public static GeoPoint resolveAddressOnGraph(String rawAddress, LineGraph graph, HttpClient client) {
        String firstLine = rawAddress.split(",")[0].trim();
        String streetPart = extractStreetName(rawAddress);
        String normStreet = normalizeKey(streetPart);

        int houseNum = extractLeadingNumber(firstLine);

        // 1. Check exact house number + street tagged inside the .osm file
        for (HouseAddress ha : graph.addresses()) {
            if (normalizeKey(ha.streetName()).equals(normStreet)
                    && extractLeadingNumber(ha.houseNumber()) == houseNum
                    && houseNum > 0) {
                return new GeoPoint(rawAddress, ha.streetName(), ha.centroid().lat(), ha.centroid().lon());
            }
        }

        // 2. Interpolate along the matching street's polyline in the .osm road graph
        List<OsmModel.GeoPoint> streetLine = collectStreetPolyline(graph, normStreet);
        if (streetLine.size() >= 2) {
            double totalMeters = 0.0;
            for (int i = 0; i < streetLine.size() - 1; i++) {
                totalMeters += streetLine.get(i).distanceMetersTo(streetLine.get(i + 1));
            }
            // Typical UK terraced street has ~1 house number every 2.8m across both sides
            double maxHouse = Math.max(20.0, totalMeters / 2.8);
            for (HouseAddress ha : graph.addresses()) {
                if (normalizeKey(ha.streetName()).equals(normStreet)) {
                    int n = extractLeadingNumber(ha.houseNumber());
                    if (n > maxHouse) maxHouse = n;
                }
            }
            double fraction = houseNum > 0
                    ? Math.max(0.05, Math.min(0.95, houseNum / maxHouse))
                    : 0.5;

            OsmModel.GeoPoint interp = interpolateAlongPolyline(streetLine, fraction);
            return new GeoPoint(rawAddress, streetPart, interp.lat(), interp.lon());
        }

        // 3. Fallback to Nominatim only if the street doesn't exist in the uploaded .osm
        return resolveAddress(rawAddress, Map.of(), client);
    }

    private static List<OsmModel.GeoPoint> collectStreetPolyline(LineGraph graph, String normStreet) {
        List<List<OsmModel.GeoPoint>> wayPolylines = new ArrayList<>();
        java.util.Set<Long> seenWays = new java.util.HashSet<>();
        boolean isOneWay = false;

        for (OsmModel.DirectedSegment seg : graph.segments()) {
            if (normalizeKey(seg.streetName()).equals(normStreet) && seenWays.add(seg.osmWayId())) {
                if (!seg.geometry().isEmpty()) {
                    wayPolylines.add(new ArrayList<>(seg.geometry()));
                    if (seg.isOneWay()) isOneWay = true;
                }
            }
        }
        if (wayPolylines.isEmpty()) return List.of();

        // Start from an outer endpoint (preferring west/south low-number start when two-way)
        wayPolylines.sort((a, b) -> {
            OsmModel.GeoPoint pa = a.get(0);
            OsmModel.GeoPoint pb = b.get(0);
            int cmpLon = Double.compare(pa.lon(), pb.lon());
            return cmpLon != 0 ? cmpLon : Double.compare(pa.lat(), pb.lat());
        });

        List<OsmModel.GeoPoint> stitched = new ArrayList<>(wayPolylines.remove(0));
        if (!isOneWay && stitched.size() >= 2) {
            OsmModel.GeoPoint first = stitched.get(0);
            OsmModel.GeoPoint last = stitched.get(stitched.size() - 1);
            if (last.lon() < first.lon() || (last.lon() == first.lon() && last.lat() < first.lat())) {
                java.util.Collections.reverse(stitched);
            }
        }

        while (!wayPolylines.isEmpty()) {
            OsmModel.GeoPoint tail = stitched.get(stitched.size() - 1);
            int bestIdx = 0;
            boolean reverseBest = false;
            double bestDist = Double.MAX_VALUE;

            for (int i = 0; i < wayPolylines.size(); i++) {
                List<OsmModel.GeoPoint> candidate = wayPolylines.get(i);
                double dHead = tail.distanceMetersTo(candidate.get(0));
                double dTail = tail.distanceMetersTo(candidate.get(candidate.size() - 1));
                if (dHead < bestDist) {
                    bestDist = dHead;
                    bestIdx = i;
                    reverseBest = false;
                }
                if (!isOneWay && dTail < bestDist) {
                    bestDist = dTail;
                    bestIdx = i;
                    reverseBest = true;
                }
            }

            List<OsmModel.GeoPoint> next = wayPolylines.remove(bestIdx);
            if (reverseBest) {
                java.util.Collections.reverse(next);
            }
            stitched.addAll(next.subList(1, next.size()));
        }

        return stitched;
    }


private static OsmModel.GeoPoint interpolateAlongPolyline(List<OsmModel.GeoPoint> line, double fraction) {
        double totalMeters = 0.0;
        for (int i = 0; i < line.size() - 1; i++) {
            totalMeters += line.get(i).distanceMetersTo(line.get(i + 1));
        }
        double targetMeters = totalMeters * fraction;
        double walked = 0.0;

        for (int i = 0; i < line.size() - 1; i++) {
            OsmModel.GeoPoint a = line.get(i);
            OsmModel.GeoPoint b = line.get(i + 1);
            double segLen = a.distanceMetersTo(b);
            if (walked + segLen >= targetMeters && segLen > 0) {
                double t = (targetMeters - walked) / segLen;
                double lat = a.lat() + t * (b.lat() - a.lat());
                double lon = a.lon() + t * (b.lon() - a.lon());
                return new OsmModel.GeoPoint(lat, lon);
            }
            walked += segLen;
        }
        return line.get(line.size() - 1);
    }

    private static int extractLeadingNumber(String text) {
        if (text == null) return -1;
        int num = 0;
        boolean found = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                num = num * 10 + (c - '0');
                found = true;
            } else if (found) {
                break;
            }
        }
        return found ? num : -1;
    }

    private static GeoPoint resolveAddress(String rawAddress, Map<String, double[]> osmIndex, HttpClient client) {
        String streetPart = extractStreetName(rawAddress);
        String prefixKey = normalizeKey(rawAddress.split(",")[0]);

        if (osmIndex.containsKey(prefixKey)) {
            double[] c = osmIndex.get(prefixKey);
            return new GeoPoint(rawAddress, streetPart, c[0], c[1]);
        }

        // Fallback: OpenStreetMap Nominatim lookup scoped to UK (gb)
        try {
            String encoded = URLEncoder.encode(rawAddress, StandardCharsets.UTF_8);
            StringBuilder nomUrl = new StringBuilder();
                nomUrl.append("https://nominatim.")
                .append("openstreetmap.org")
                .append("/search?format=json&countrycodes=gb&limit=1&q=")
                .append(encoded);
URI uri = URI.create(nomUrl.toString());
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .header("User-Agent", "PluckierLastMileRouter/1.0 (https://pluckier.co.uk)")
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                String latStr = JsonUtils.extractJsonString(resp.body(), "lat");
                String lonStr = JsonUtils.extractJsonString(resp.body(), "lon");
                if (latStr != null && lonStr != null) {
                    Thread.sleep(1050); // Respect Nominatim 1 req/sec policy
                    return new GeoPoint(rawAddress, streetPart, Double.parseDouble(latStr), Double.parseDouble(lonStr));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String normalizeKey(String s) {
        return s.toLowerCase(Locale.UK)
                .replaceAll("\\broad\\b", "rd")
                .replaceAll("\\bstreet\\b", "st")
                .replaceAll("\\bavenue\\b", "ave")
                .replaceAll("[^a-z0-9 ]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String extractStreetName(String rawAddress) {
        String firstLine = rawAddress.split(",")[0].trim();
        return firstLine.replaceFirst("^\\d+[a-zA-Z]?\\s+", "").trim();
    }

    
}