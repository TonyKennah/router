package com.kennah.router;

import com.kennah.router.graph.OsmLineGraphBuilder;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.sim.SyntheticManifestGenerator;
import com.kennah.router.snap.ParcelSnapper;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;
import com.kennah.router.solver.AsymmetricRouteSolver;
import com.kennah.router.solver.AsymmetricRouteSolver.RouteMetrics;
import com.kennah.router.export.GeoJsonRouteExporter;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;
import java.util.stream.Collectors;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiStreetManifestBenchmarkTest {

    @Test
    void eliminatesPingPongAcrossTwentyWavertreeStreets() throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/wavertree-patch.osm")) {
            assertNotNull(is, "wavertree-patch.osm missing from src/test/resources");

            LineGraph graph = new OsmLineGraphBuilder().build(is);

            // Generate 80 equal-priority parcels spread across 20 real Wavertree streets
            SyntheticManifestGenerator generator = new SyntheticManifestGenerator();
            List<ParcelDrop> parcels = generator.generateBalancedManifest(graph, 80, 20, 42L);

            // 1. Snap & Cluster onto Physical Street Segments
            ParcelSnapper snapper = new ParcelSnapper();
            List<DeliveryCluster> clusters = snapper.snapAndCluster(graph, parcels);

            // 2. Run Naive Unclustered Baseline
            AsymmetricRouteSolver solver = new AsymmetricRouteSolver();
            RouteMetrics naiveMetrics = solver.solveNaivePingPongBaseline(clusters, parcels);

            // 3. Solve Asymmetric TSP on the Line Graph
            RouteMetrics optimizedMetrics = solver.solveOptimized(graph, clusters);

            System.out.println("=========================================================");
            System.out.println(" 20-STREET WAVERTREE BENCHMARK (80 EQUAL-PRIORITY PARCELS)");
            System.out.println("=========================================================");
            System.out.printf("Total Parcels:                  %d%n", parcels.size());
            System.out.printf("Collapsed Street Clusters:      %d%n", clusters.size());
            System.out.println("---------------------------------------------------------");
            System.out.printf("NAIVE ROUTER    -> Street Switches: %2d | Ping-Pongs: %2d%n",
                naiveMetrics.totalStreetSwitches(), naiveMetrics.streetPingPongs());
            System.out.printf("LINE-GRAPH ATSP -> Street Switches: %2d | Ping-Pongs: %2d%n",
                optimizedMetrics.totalStreetSwitches(), optimizedMetrics.streetPingPongs());
            System.out.println("---------------------------------------------------------");
            System.out.println("ORDERED STOP SEQUENCE (NO U-TURNS / ONE-WAY SAFE):");

            int stopNum = 1;
            for (DeliveryCluster cluster : optimizedMetrics.orderedStops()) {
                String houseNums = cluster.drops().stream()
                    .map(d -> d.address().houseNumber())
                    .distinct()
                    .collect(Collectors.joining(", "));
                String oneWayFlag = cluster.segment().isOneWay() ? " [ONE-WAY]" : "";

                System.out.printf("Stop %2d | %-26s%s | %d parcels -> Nos: [%s]%n",
                    stopNum++,
                    cluster.segment().streetName(),
                    oneWayFlag,
                    cluster.drops().size(),
                    houseNums
                );
            }
            System.out.println("=========================================================");

            assertTrue(optimizedMetrics.streetPingPongs() < naiveMetrics.streetPingPongs(),
                "Line-graph solver should dramatically reduce street ping-pongs");
        
            GeoJsonRouteExporter exporter = new GeoJsonRouteExporter();
            Path geoJsonOut = Path.of("target", "wavertree-optimized.geojson");
            exporter.exportOptimizedRoute(graph, optimizedMetrics.orderedStops(), geoJsonOut);
            System.out.println("Exported interactive map GeoJSON -> " + geoJsonOut.toAbsolutePath());
        }
    }
}
