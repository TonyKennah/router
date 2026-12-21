package com.kennah.router;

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
import com.kennah.router.utils.JsonUtils;
import com.kennah.router.utils.AddressResolver;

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
            List<String> addresses = JsonUtils.extractJsonStringArray(body, "addresses");
            String osmXml = JsonUtils.extractJsonString(body, "osmXml");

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
                GeoPoint point = AddressResolver.resolveAddressOnGraph(rawAddress, graph, httpClient);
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
            String responseJson = JsonUtils.buildResponseJson(elapsedMs, orderedStops, unresolved, googleMapsLegs);
            sendJson(exchange, 200, responseJson);

        } catch (Throwable t) {
            t.printStackTrace();
            String msg = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            sendJson(exchange, 500, "{\"error\":\"" + JsonUtils.escapeJson(msg) + "\"}");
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
                                String key = AddressResolver.normalizeKey(houseNumber + " " + street);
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
}
