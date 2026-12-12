package com.kennah.router;

import com.kennah.router.export.GeoJsonRouteExporter;
import com.kennah.router.graph.OsmLineGraphBuilder;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.sim.SyntheticManifestGenerator;
import com.kennah.router.snap.ParcelSnapper;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;
import com.kennah.router.solver.AsymmetricRouteSolver;
import com.kennah.router.solver.AsymmetricRouteSolver.RouteMetrics;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

public class RouteOptimizerCli {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("Usage: java -cp target/classes com.kennah.router.RouteOptimizerCli <path-to-map.osm> [parcels=80] [streets=20] [seed=42]");
            System.exit(1);
        }

        Path osmPath = Path.of(args[0]);
        int parcelCount = args.length > 1 ? Integer.parseInt(args[1]) : 80;
        int streetCount = args.length > 2 ? Integer.parseInt(args[2]) : 20;
        long seed = args.length > 3 ? Long.parseLong(args[3]) : 42L;

        System.out.println("Loading OSM road network from: " + osmPath.toAbsolutePath());
        LineGraph graph;
        try (InputStream is = Files.newInputStream(osmPath)) {
            graph = new OsmLineGraphBuilder().build(is);
        }
        System.out.printf("Graph built: %d directed segments | %d mapped addresses%n",
            graph.segments().size(), graph.addresses().size());

        // Generate synthetic manifest (or swap in real CSV/JSON drops)
        SyntheticManifestGenerator generator = new SyntheticManifestGenerator();
        List<ParcelDrop> parcels = generator.generateBalancedManifest(graph, parcelCount, streetCount, seed);

        // Snap, cluster, and solve Asymmetric TSP on Line Graph
        List<DeliveryCluster> clusters = new ParcelSnapper().snapAndCluster(graph, parcels);
        AsymmetricRouteSolver solver = new AsymmetricRouteSolver();
        RouteMetrics naive = solver.solveNaivePingPongBaseline(clusters, parcels);
        RouteMetrics optimized = solver.solveOptimized(graph, clusters);

        System.out.printf("Naive Ping-Pongs: %d | Optimized Ping-Pongs: %d%n",
            naive.streetPingPongs(), optimized.streetPingPongs());

        int stopNum = 1;
        for (DeliveryCluster cluster : optimized.orderedStops()) {
            String houseNos = cluster.drops().stream()
                .map(d -> d.address().houseNumber())
                .distinct()
                .collect(Collectors.joining(", "));
            System.out.printf("Stop %2d | %-28s | %d parcels -> Nos: [%s]%n",
                stopNum++, cluster.segment().streetName(), cluster.drops().size(), houseNos);
        }

        String baseName = osmPath.getFileName().toString().replaceFirst("\\.osm$", "");
        Path geoJsonOut = Path.of("target", baseName + "-optimized.geojson");
        new GeoJsonRouteExporter().exportOptimizedRoute(graph, optimized.orderedStops(), geoJsonOut);
        System.out.println("Exported GeoJSON -> " + geoJsonOut.toAbsolutePath());
    }
}
