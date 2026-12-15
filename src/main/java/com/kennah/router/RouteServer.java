package uk.co.pluckier.router;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import com.kennah.router.graph.OsmLineGraphBuilder;
import com.kennah.router.model.OsmModel;
import com.kennah.router.model.OsmModel.HouseAddress;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.snap.ParcelSnapper;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;
import com.kennah.router.solver.AsymmetricRouteSolver;
import com.kennah.router.solver.AsymmetricRouteSolver.RouteMetrics;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public class RouteServer {

    public record GeoPoint(String address, String street, double lat, double lon) {}

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/health", exchange -> {
            addCorsHeaders(exchange.getResponseHeaders());
            sendJson(exchange, 200, "{\"status\":\"ok\"}");
        });

        server.createContext("/solve", RouteServer::handleSolve);
        server.start();
        System.out.println("Zero-dependency RouteServer listening on http://localhost:" + port);
    }

    private static void handleSolve(HttpExchange exchange) throws IOException {
        addCorsHeaders(exchange.getResponseHeaders());

        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed. Use POST /solve.\"}");
            return;
        }

        long startNanos = System.nanoTime();
        try {
            String body = readRequestBody(exchange);
            List<String> addresses = extractJsonStringArray(body, "addresses");
            String osmXml = extractJsonString(body, "osmXml");

            if (addresses.isEmpty() || osmXml == null || osmXml.isBlank()) {
                sendJson(exchange, 400, "{\"error\":\"Both 'addresses' (array) and 'osmXml' (string) are required.\"}");
                return;
            }

            // 1. Build the directed line graph once from the uploaded OSM XML
            LineGraph graph;
            try (InputStream is = new ByteArrayInputStream(osmXml.getBytes(StandardCharsets.UTF_8))) {
                graph = new OsmLineGraphBuilder().build(is);
            }

            // 2. Resolve pasted UK addresses -> exact OSM tags or interpolated street polylines
            List<GeoPoint> resolvedStops = new ArrayList<>();
            List<String> unresolved = new ArrayList<>();
            HttpClient httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            for (String rawAddress : addresses) {
                GeoPoint point = resolveAddressOnGraph(rawAddress, graph, httpClient);
                if (point != null) {
                    resolvedStops.add(point);
                } else {
                    unresolved.add(rawAddress);
                }
            }

            if (resolvedStops.size() < 2) {
                sendJson(exchange, 422, "{\"error\":\"Need at least 2 resolvable addresses to build a route.\"}");
                return;
            }

            // 3. Run your Line-Graph ATSP Solver using the already-built graph
            List<GeoPoint> orderedStops = solveWithEngine(graph, resolvedStops);

            // 4. Generate 10-stop Google Maps navigation legs
            List<String> googleMapsLegs = buildGoogleMapsLegs(orderedStops);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            String responseJson = buildResponseJson(elapsedMs, orderedStops, unresolved, googleMapsLegs);
            sendJson(exchange, 200, responseJson);

        } catch (Throwable t) {
            t.printStackTrace();
            String msg = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            sendJson(exchange, 500, "{\"error\":\"" + escapeJson(msg) + "\"}");
        }
    }

    private static List<GeoPoint> solveWithEngine(LineGraph graph, List<GeoPoint> stops) {
        List<ParcelDrop> parcels = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            GeoPoint s = stops.get(i);
            String firstLine = s.address().split(",")[0].trim();
            String houseNo = firstLine.contains(" ") ? firstLine.split("\\s+", 2)[0] : String.valueOf(i + 1);
            HouseAddress addr = new HouseAddress(
                    -(i + 1L),
                    houseNo,
                    s.street(),
                    new OsmModel.GeoPoint(s.lat(), s.lon())
            );
            parcels.add(new ParcelDrop("PKG-" + (i + 1), addr));
        }

        List<DeliveryCluster> clusters = new ParcelSnapper().snapAndCluster(graph, parcels);
        if (clusters.isEmpty()) {
            return new ArrayList<>(stops);
        }

        int startClusterIdx = 0;
        for (int i = 0; i < clusters.size(); i++) {
            boolean hasOrigin = clusters.get(i).drops().stream()
                    .anyMatch(d -> "PKG-1".equals(d.parcelId()));
            if (hasOrigin) {
                startClusterIdx = i;
                break;
            }
        }

        AsymmetricRouteSolver solver = new AsymmetricRouteSolver();
        RouteMetrics optimized = solver.solveOptimized(graph, clusters, startClusterIdx);
        List<DeliveryCluster> tour = optimized.orderedStops();

        List<GeoPoint> ordered = new ArrayList<>();
        OsmModel.GeoPoint previousExit = null;

        for (DeliveryCluster cluster : tour) {
            String streetName = cluster.segment().streetName();
            List<ParcelDrop> drops = new ArrayList<>(cluster.drops());

            if (!cluster.segment().isOneWay() && drops.size() > 1 && previousExit != null) {
                OsmModel.GeoPoint firstCoord = drops.get(0).address().centroid();
                OsmModel.GeoPoint lastCoord = drops.get(drops.size() - 1).address().centroid();
                if (previousExit.distanceMetersTo(lastCoord) < previousExit.distanceMetersTo(firstCoord)) {
                    java.util.Collections.reverse(drops);
                }
            }

            for (ParcelDrop drop : drops) {
                HouseAddress a = drop.address();
                // Find the matching original address string so postcodes stay intact
                String fullLabel = stops.stream()
                        .filter(st -> Math.abs(st.lat() - a.centroid().lat()) < 0.00001
                                && Math.abs(st.lon() - a.centroid().lon()) < 0.00001)
                        .map(GeoPoint::address)
                        .findFirst()
                        .orElse((a.houseNumber() + " " + streetName + ", Liverpool").trim());
                ordered.add(new GeoPoint(fullLabel, streetName, a.centroid().lat(), a.centroid().lon()));
                previousExit = a.centroid();
            }
        }
        return ordered;
    }





    private static GeoPoint resolveAddressOnGraph(String rawAddress, LineGraph graph, HttpClient client) {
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

    /**
     * Streams the uploaded .osm XML to extract any addr:housenumber + addr:street coordinates
     * so local lookups happen in-memory with zero external API calls.
     */
    private static Map<String, double[]> indexOsmAddresses(String osmXml) {
        Map<String, double[]> index = new HashMap<>();
        Map<Long, double[]> nodeCoords = new HashMap<>();

        try {
            XMLInputFactory factory = XMLInputFactory.newInstance();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            XMLStreamReader reader = factory.createXMLStreamReader(
                    new ByteArrayInputStream(osmXml.getBytes(StandardCharsets.UTF_8))
            );

            Long currentId = null;
            Double currentLat = null;
            Double currentLon = null;
            List<Long> wayNodeRefs = new ArrayList<>();
            String houseNumber = null;
            String street = null;
            String currentElement = "";

            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String name = reader.getLocalName();
                    if ("node".equals(name) || "way".equals(name)) {
                        currentElement = name;
                        currentId = Long.parseLong(reader.getAttributeValue(null, "id"));
                        wayNodeRefs.clear();
                        houseNumber = null;
                        street = null;
                        if ("node".equals(name)) {
                            currentLat = Double.parseDouble(reader.getAttributeValue(null, "lat"));
                            currentLon = Double.parseDouble(reader.getAttributeValue(null, "lon"));
                            nodeCoords.put(currentId, new double[]{currentLat, currentLon});
                        } else {
                            currentLat = null;
                            currentLon = null;
                        }
                    } else if ("nd".equals(name) && "way".equals(currentElement)) {
                        String ref = reader.getAttributeValue(null, "ref");
                        if (ref != null) {
                            wayNodeRefs.add(Long.parseLong(ref));
                        }
                    } else if ("tag".equals(name)) {
                        String k = reader.getAttributeValue(null, "k");
                        String v = reader.getAttributeValue(null, "v");
                        if ("addr:housenumber".equals(k)) houseNumber = v;
                        if ("addr:street".equals(k)) street = v;
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String name = reader.getLocalName();
                    if ("node".equals(name) || "way".equals(name)) {
                        if (houseNumber != null && street != null) {
                            double[] coords = null;
                            if (currentLat != null && currentLon != null) {
                                coords = new double[]{currentLat, currentLon};
                            } else if (!wayNodeRefs.isEmpty()) {
                                coords = computeCentroid(wayNodeRefs, nodeCoords);
                            }
                            if (coords != null) {
                                String key = normalizeKey(houseNumber + " " + street);
                                index.putIfAbsent(key, coords);
                            }
                        }
                        currentElement = "";
                    }
                }
            }
            reader.close();
        } catch (Exception ignored) {
            // Fall back cleanly to Nominatim if XML has partial metadata
        }
        return index;
    }

    private static double[] computeCentroid(List<Long> refs, Map<Long, double[]> nodeCoords) {
        double sumLat = 0;
        double sumLon = 0;
        int count = 0;
        for (Long ref : refs) {
            double[] c = nodeCoords.get(ref);
            if (c != null) {
                sumLat += c[0];
                sumLon += c[1];
                count++;
            }
        }
        return count == 0 ? null : new double[]{sumLat / count, sumLon / count};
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
                String latStr = extractJsonString(resp.body(), "lat");
                String lonStr = extractJsonString(resp.body(), "lon");
                if (latStr != null && lonStr != null) {
                    Thread.sleep(1050); // Respect Nominatim 1 req/sec policy
                    return new GeoPoint(rawAddress, streetPart, Double.parseDouble(latStr), Double.parseDouble(lonStr));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }


    private static List<String> buildGoogleMapsLegs(List<GeoPoint> stops) {
        List<String> urls = new ArrayList<>();
        int maxStopsPerLeg = 10;
        int idx = 0;

        while (idx < stops.size() - 1) {
            int endIdx = Math.min(idx + maxStopsPerLeg - 1, stops.size() - 1);
            GeoPoint origin = stops.get(idx);
            GeoPoint destination = stops.get(endIdx);

            StringBuilder sb = new StringBuilder();
            sb.append("https://www.")
              .append("google.com")
              .append("/maps/dir/?api=1")
              .append("&origin=").append(encodeAddress(origin))
              .append("&destination=").append(encodeAddress(destination))
              .append("&travelmode=driving");

            if (endIdx - idx > 1) {
                sb.append("&waypoints=");
                for (int w = idx + 1; w < endIdx; w++) {
                    if (w > idx + 1) sb.append("%7C");
                    sb.append(encodeAddress(stops.get(w)));
                }
            }
            urls.add(sb.toString());
            idx = endIdx;
        }
        return urls;
    }

    private static String encodeAddress(GeoPoint point) {
        String addr = point.address();
        if (!addr.toLowerCase().contains("liverpool")) {
            addr = addr + ", Liverpool, UK";
        }
        return java.net.URLEncoder.encode(addr, StandardCharsets.UTF_8);
    }


    private static String formatCoord(GeoPoint p) {
        return String.format(Locale.US, "%.6f,%.6f", p.lat(), p.lon());
    }

    private static String normalizeKey(String s) {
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


    private static String readRequestBody(HttpExchange exchange) throws IOException {
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        try (InputStream raw = exchange.getRequestBody();
             InputStream in = "gzip".equalsIgnoreCase(encoding) ? new GZIPInputStream(raw) : raw) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "POST, GET, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Content-Encoding");
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String extractJsonString(String json, String key) {
        String search = "\"" + key + "\"";
        int keyIdx = json.indexOf(search);
        if (keyIdx == -1) return null;

        int colonIdx = json.indexOf(':', keyIdx + search.length());
        if (colonIdx == -1) return null;

        int startQuote = json.indexOf('"', colonIdx + 1);
        if (startQuote == -1) return null;

        StringBuilder sb = new StringBuilder();
        boolean escaping = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaping) {
                switch (c) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        }
                    }
                    default -> sb.append(c);
                }
                escaping = false;
            } else if (c == '\\') {
                escaping = true;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }


    private static List<String> extractJsonStringArray(String json, String key) {
        List<String> items = new ArrayList<>();
        Pattern arrPattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL);
        Matcher arrMatcher = arrPattern.matcher(json);
        if (!arrMatcher.find()) return items;

        Matcher itemMatcher = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(arrMatcher.group(1));
        while (itemMatcher.find()) {
            items.add(itemMatcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\").trim());
        }
        return items;
    }

    private static String buildResponseJson(
            long solveTimeMs,
            List<GeoPoint> orderedStops,
            List<String> unresolved,
            List<String> googleMapsLegs
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"solveTimeMs\":").append(solveTimeMs).append(",\"orderedStops\":[");
        for (int i = 0; i < orderedStops.size(); i++) {
            GeoPoint p = orderedStops.get(i);
            if (i > 0) sb.append(",");
            sb.append("{")
                    .append("\"stopNumber\":").append(i + 1).append(",")
                    .append("\"address\":\"").append(escapeJson(p.address())).append("\",")
                    .append("\"street\":\"").append(escapeJson(p.street())).append("\",")
                    .append("\"lat\":").append(String.format(Locale.US, "%.6f", p.lat())).append(",")
                    .append("\"lon\":").append(String.format(Locale.US, "%.6f", p.lon()))
                    .append("}");
        }
        sb.append("],\"unresolved\":[");
        for (int i = 0; i < unresolved.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(escapeJson(unresolved.get(i))).append("\"");
        }
        sb.append("],\"googleMapsLegs\":[");
        for (int i = 0; i < googleMapsLegs.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(escapeJson(googleMapsLegs.get(i))).append("\"");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
