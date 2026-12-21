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
import com.kennah.router.utils.AddressResolver;
import com.kennah.router.utils.GoogleMapsLinkBuilder;
import com.kennah.router.utils.JsonUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;


public class RouteServer {

    private static final String VERSION = System.getProperty("router.version", "1.0.0");
    private static final int MAX_BODY_BYTES = 10 * 1024 * 1024;
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private static final class PayloadTooLargeException extends IOException {}
    public record GeoPoint(String address, String street, double lat, double lon) {}

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/health", exchange -> {
            try {
                addCorsHeaders(exchange.getResponseHeaders());
                sendJson(
                    exchange,
                    200,
                    "{\"status\":\"ok\",\"version\":\"" + JsonUtils.escapeJson(VERSION) + "\"}"
                );
            } finally {
                exchange.close();
            }
        });

        server.createContext("/solve", RouteServer::handleSolve);
        server.start();
        System.out.println("Zero-dependency RouteServer listening on http://localhost:" + port);
    }

    private static void handleSolve(HttpExchange exchange) throws IOException {
        try {
            addCorsHeaders(exchange.getResponseHeaders());

            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed. Use POST /solve.\"}");
                return;
            }

            String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
            if (contentLengthHeader != null) {
                try {
                    if (Long.parseLong(contentLengthHeader.trim()) > MAX_BODY_BYTES) {
                        sendJson(exchange, 413, "{\"error\":\"Request body exceeds 10 MiB limit.\"}");
                        return;
                    }
                } catch (NumberFormatException ignored) {
                    sendJson(exchange, 400, "{\"error\":\"Invalid Content-Length header.\"}");
                    return;
                }
            }

            long startNanos = System.nanoTime();
            String body = readRequestBody(exchange, MAX_BODY_BYTES);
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

            for (String rawAddress : addresses) {
                GeoPoint point = AddressResolver.resolveAddressOnGraph(rawAddress, graph, HTTP_CLIENT);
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

            // 3. Run the Line-Graph ATSP Solver using the already-built graph
            List<GeoPoint> orderedStops = solveWithEngine(graph, resolvedStops);

            // 4. Generate 10-stop Google Maps navigation legs
            List<String> googleMapsLegs = GoogleMapsLinkBuilder.buildLegs(orderedStops);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            String responseJson = JsonUtils.buildResponseJson(elapsedMs, orderedStops, unresolved, googleMapsLegs);
            sendJson(exchange, 200, responseJson);

        } catch (PayloadTooLargeException e) {
            sendJson(exchange, 413, "{\"error\":\"Request body exceeds 10 MiB limit.\"}");
        } catch (Exception e) {
            e.printStackTrace();
            String msg = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            sendJson(exchange, 500, "{\"error\":\"" + JsonUtils.escapeJson(msg) + "\"}");
        } finally {
            exchange.close();
        }
    }

    private static List<GeoPoint> solveWithEngine(LineGraph graph, List<GeoPoint> stops) {
        List<ParcelDrop> parcels = new ArrayList<>(stops.size());
        Map<String, GeoPoint> stopsById = new HashMap<>(stops.size());

        for (int i = 0; i < stops.size(); i++) {
            GeoPoint s = stops.get(i);
            String parcelId = "PKG-" + (i + 1);
            String firstLine = s.address().split(",")[0].trim();
            String houseNo = firstLine.contains(" ") ? firstLine.split("\\s+", 2)[0] : String.valueOf(i + 1);
            HouseAddress addr = new HouseAddress(
                    -(i + 1L),
                    houseNo,
                    s.street(),
                    new OsmModel.GeoPoint(s.lat(), s.lon())
            );
            parcels.add(new ParcelDrop(parcelId, addr));
            stopsById.put(parcelId, s);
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

        List<GeoPoint> ordered = new ArrayList<>(stops.size());
        OsmModel.GeoPoint previousExit = null;

        for (DeliveryCluster cluster : tour) {
            String streetName = cluster.segment().streetName();
            List<ParcelDrop> drops = new ArrayList<>(cluster.drops());

            if (!cluster.segment().isOneWay() && drops.size() > 1 && previousExit != null) {
                OsmModel.GeoPoint firstCoord = drops.get(0).address().centroid();
                OsmModel.GeoPoint lastCoord = drops.get(drops.size() - 1).address().centroid();
                if (previousExit.distanceMetersTo(lastCoord) < previousExit.distanceMetersTo(firstCoord)) {
                    Collections.reverse(drops);
                }
            }

            for (ParcelDrop drop : drops) {
                HouseAddress a = drop.address();
                GeoPoint original = stopsById.get(drop.parcelId());
                String fullLabel = original != null
                        ? original.address()
                        : (a.houseNumber() + " " + streetName + ", Liverpool").trim();
                ordered.add(new GeoPoint(fullLabel, streetName, a.centroid().lat(), a.centroid().lon()));
                previousExit = a.centroid();
            }
        }
        return ordered;
    }

    private static String readRequestBody(HttpExchange exchange, int maxBytes) throws IOException {
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        boolean gzip = "gzip".equalsIgnoreCase(encoding);
        try (InputStream raw = exchange.getRequestBody();
            InputStream in = gzip ? new GZIPInputStream(raw) : raw) {
            byte[] buf = new byte[8192];
            int total = 0;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new PayloadTooLargeException();
                }
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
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
