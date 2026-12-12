package com.kennah.router;

import com.kennah.router.graph.OsmLineGraphBuilder;
import com.kennah.router.model.OsmModel.HouseAddress;
import com.kennah.router.model.OsmModel.LineGraph;
import com.kennah.router.snap.ParcelSnapper;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;
import com.kennah.router.solver.AsymmetricRouteSolver;
import com.kennah.router.solver.AsymmetricRouteSolver.RouteMetrics;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WavertreeRoutingComparisonTest {

    @Test
    void comparesNaivePingPongVsLineGraphClusteredRoute() throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/wavertree-patch.osm")) {
            assertNotNull(is, "wavertree-patch.osm missing from src/test/resources");

            LineGraph graph = new OsmLineGraphBuilder().build(is);

            // Simulate a randomized van manifest of 80 equal-priority parcels from the 114 Wavertree houses
            List<HouseAddress> shuffledHouses = new ArrayList<>(graph.addresses());
            Collections.shuffle(shuffledHouses, new Random(42));
            List<HouseAddress> manifestHouses = shuffledHouses.subList(0, Math.min(80, shuffledHouses.size()));

            List<ParcelDrop> parcels = new ArrayList<>();
            for (int i = 0; i < manifestHouses.size(); i++) {
                parcels.add(new ParcelDrop(String.format("RM-%03d", i + 1), manifestHouses.get(i)));
            }

            // 1. Snap & Cluster onto Physical Street Segments (osmWayId)
            ParcelSnapper snapper = new ParcelSnapper();
            List<DeliveryCluster> clusters = snapper.snapAndCluster(graph, parcels);

            // 2. Run Naive Unclustered Baseline (using the real snapped street names)
            AsymmetricRouteSolver solver = new AsymmetricRouteSolver();
            RouteMetrics naiveMetrics = solver.solveNaivePingPongBaseline(clusters, parcels);

            // 3. Solve Asymmetric TSP on the Line Graph
            RouteMetrics optimizedMetrics = solver.solveOptimized(graph, clusters);

            System.out.println("=========================================================");
            System.out.println(" ROYAL MAIL WAVERTREE ROUTE OPTIMIZATION BENCHMARK");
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

            assertTrue(optimizedMetrics.streetPingPongs() <= naiveMetrics.streetPingPongs(),
                "Line-graph solver should reduce or eliminate street ping-pongs");
        }
    }
}
