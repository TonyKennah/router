package com.kennah.router.solver;

import com.kennah.router.model.OsmModel.*;
import com.kennah.router.snap.ParcelSnapper.DeliveryCluster;
import com.kennah.router.snap.ParcelSnapper.ParcelDrop;

import java.util.*;

public class AsymmetricRouteSolver {

    public record RouteMetrics(
        List<DeliveryCluster> orderedStops,
        double totalDrivingSeconds,
        double totalServiceSeconds,
        int streetPingPongs, // Number of times driver returns to a street already left earlier
        int totalStreetSwitches
    ) {}

    public RouteMetrics solveOptimized(LineGraph graph, List<DeliveryCluster> clusters) {
        int n = clusters.size();
        if (n <= 1) {
            return evaluateSequence(clusters, new double[n][n]);
        }

        // 1. Build N x N Asymmetric Legal Driving Cost Matrix via Dijkstra on Line Graph
        double[][] costMatrix = buildAsymmetricCostMatrix(graph, clusters);

        // 2. Construct initial tour via Nearest Insertion (respecting asymmetric costs)
        List<Integer> tour = buildNearestInsertionTour(costMatrix);

        // 3. Polish tour with Asymmetric Relocate (Or-Opt) Local Search to eliminate ping-pongs
        tour = improveWithRelocate(tour, costMatrix);

        List<DeliveryCluster> ordered = new ArrayList<>(n);
        for (int idx : tour) {
            ordered.add(clusters.get(idx));
        }
        return evaluateSequence(ordered, costMatrix);
    }

    /**
     * Simulates a naive GPS router that sorts individual drops purely by straight-line
     * greedy nearest-neighbor without street-segment clustering or turn penalties.
     */
        public RouteMetrics solveNaivePingPongBaseline(List<DeliveryCluster> clusters, List<ParcelDrop> rawParcels) {
        if (rawParcels.isEmpty()) {
            return new RouteMetrics(List.of(), 0, 0, 0, 0);
        }

        // Map each parcelId to its real snapped street name (fixing blank OSM addr:street tags)
        Map<String, String> parcelToStreet = new HashMap<>();
        for (DeliveryCluster cluster : clusters) {
            for (ParcelDrop drop : cluster.drops()) {
                parcelToStreet.put(drop.parcelId(), cluster.segment().streetName());
            }
        }

        // Only route parcels that successfully snapped to a street
        List<ParcelDrop> remaining = new ArrayList<>();
        for (ParcelDrop p : rawParcels) {
            if (parcelToStreet.containsKey(p.parcelId())) {
                remaining.add(p);
            }
        }

        List<ParcelDrop> naiveOrder = new ArrayList<>(remaining.size());
        ParcelDrop current = remaining.removeFirst();
        naiveOrder.add(current);

        while (!remaining.isEmpty()) {
            ParcelDrop closest = null;
            double bestDist = Double.MAX_VALUE;
            for (ParcelDrop candidate : remaining) {
                double d = current.address().centroid().distanceMetersTo(candidate.address().centroid());
                if (d < bestDist) {
                    bestDist = d;
                    closest = candidate;
                }
            }
            remaining.remove(closest);
            naiveOrder.add(closest);
            current = closest;
        }

        // Count real street switches & ping-pongs using the snapped street names
        int pingPongs = 0;
        int switches = 0;
        Set<String> completedStreets = new HashSet<>();
        String activeStreet = parcelToStreet.get(naiveOrder.getFirst().parcelId());

        for (int i = 1; i < naiveOrder.size(); i++) {
            String nextStreet = parcelToStreet.get(naiveOrder.get(i).parcelId());
            if (!nextStreet.equalsIgnoreCase(activeStreet)) {
                switches++;
                completedStreets.add(activeStreet.toLowerCase());
                if (completedStreets.contains(nextStreet.toLowerCase())) {
                    pingPongs++;
                }
                activeStreet = nextStreet;
            }
        }

        return new RouteMetrics(List.of(), 0, naiveOrder.size() * 35.0, pingPongs, switches);
    }

        public RouteMetrics solveOptimized(LineGraph graph, List<DeliveryCluster> clusters, int startClusterIndex) {
        int n = clusters.size();
        if (n <= 1) {
            return evaluateSequence(clusters, new double[n][n]);
        }

        double[][] costMatrix = buildAsymmetricCostMatrix(graph, clusters);
        List<Integer> tour = buildNearestInsertionTourPinnedStart(costMatrix, startClusterIndex);
        tour = improveWithRelocatePinnedStart(tour, costMatrix);

        List<DeliveryCluster> ordered = new ArrayList<>(n);
        for (int idx : tour) {
            ordered.add(clusters.get(idx));
        }
        return evaluateSequence(ordered, costMatrix);
    }

    private List<Integer> buildNearestInsertionTourPinnedStart(double[][] cost, int startIdx) {
        int n = cost.length;
        boolean[] visited = new boolean[n];
        List<Integer> tour = new ArrayList<>(n);

        tour.add(startIdx);
        visited[startIdx] = true;

        while (tour.size() < n) {
            int bestCity = -1;
            int bestPos = -1;
            double bestDelta = Double.MAX_VALUE;

            for (int candidate = 0; candidate < n; candidate++) {
                if (visited[candidate]) continue;

                // Start at pos = 1 so index 0 stays pinned to startIdx
                for (int pos = 1; pos <= tour.size(); pos++) {
                    double delta;
                    if (pos == tour.size()) {
                        delta = cost[tour.getLast()][candidate];
                    } else {
                        int prev = tour.get(pos - 1);
                        int next = tour.get(pos);
                        delta = cost[prev][candidate] + cost[candidate][next] - cost[prev][next];
                    }

                    if (delta < bestDelta) {
                        bestDelta = delta;
                        bestCity = candidate;
                        bestPos = pos;
                    }
                }
            }
            tour.add(bestPos, bestCity);
            visited[bestCity] = true;
        }
        return tour;
    }

    private List<Integer> improveWithRelocatePinnedStart(List<Integer> initialTour, double[][] cost) {
        List<Integer> tour = new ArrayList<>(initialTour);
        int n = tour.size();
        boolean improved = true;

        while (improved) {
            improved = false;
            double currentCost = pathCost(tour, cost);

            // Start at i = 1 and j = 1 so index 0 never moves
            for (int i = 1; i < n; i++) {
                int node = tour.remove(i);
                for (int j = 1; j <= tour.size(); j++) {
                    if (j == i) continue;
                    tour.add(j, node);
                    double newCost = pathCost(tour, cost);
                    if (newCost + 1e-6 < currentCost) {
                        currentCost = newCost;
                        improved = true;
                        break;
                    }
                    tour.remove(j);
                }
                if (improved) break;
                tour.add(i, node);
            }
        }
        return tour;
    }



    private double[][] buildAsymmetricCostMatrix(LineGraph graph, List<DeliveryCluster> clusters) {
        int n = clusters.size();
        double[][] matrix = new double[n][n];

        Map<Long, DirectedSegment> segMap = new HashMap<>();
        for (DirectedSegment seg : graph.segments()) {
            segMap.put(seg.segmentId(), seg);
        }

        for (int i = 0; i < n; i++) {
            long startSegId = clusters.get(i).segment().segmentId();
            Map<Long, Double> distFromI = runLineGraphDijkstra(startSegId, graph, segMap);

            for (int j = 0; j < n; j++) {
                if (i == j) {
                    matrix[i][j] = 0.0;
                } else {
                    long targetSegId = clusters.get(j).segment().segmentId();
                    // High fallback penalty if disconnected on edge of bounding box
                    matrix[i][j] = distFromI.getOrDefault(targetSegId, 3600.0);
                }
            }
        }
        return matrix;
    }

    private Map<Long, Double> runLineGraphDijkstra(long startSegId, LineGraph graph, Map<Long, DirectedSegment> segMap) {
        record State(long segId, double cost) {}
        PriorityQueue<State> pq = new PriorityQueue<>(Comparator.comparingDouble(State::cost));
        Map<Long, Double> bestCost = new HashMap<>();

        bestCost.put(startSegId, 0.0);
        pq.add(new State(startSegId, 0.0));

        while (!pq.isEmpty()) {
            State curr = pq.poll();
            if (curr.cost > bestCost.getOrDefault(curr.segId, Double.MAX_VALUE)) continue;

            for (TransitionEdge edge : graph.adjacencyList().getOrDefault(curr.segId, List.of())) {
                DirectedSegment nextSeg = segMap.get(edge.toSegmentId());
                if (nextSeg == null) continue;

                double newCost = curr.cost + edge.transitionSeconds() + nextSeg.baseDriveSeconds();
                if (newCost < bestCost.getOrDefault(nextSeg.segmentId(), Double.MAX_VALUE)) {
                    bestCost.put(nextSeg.segmentId(), newCost);
                    pq.add(new State(nextSeg.segmentId(), newCost));
                }
            }
        }
        return bestCost;
    }

    private List<Integer> buildNearestInsertionTour(double[][] cost) {
        int n = cost.length;
        boolean[] visited = new boolean[n];
        List<Integer> tour = new ArrayList<>(n);

        tour.add(0);
        visited[0] = true;

        while (tour.size() < n) {
            int bestCity = -1;
            int bestPos = -1;
            double bestDelta = Double.MAX_VALUE;

            for (int candidate = 0; candidate < n; candidate++) {
                if (visited[candidate]) continue;

                // Try inserting candidate at every position in current open path
                for (int pos = 0; pos <= tour.size(); pos++) {
                    double delta;
                    if (pos == 0) {
                        delta = cost[candidate][tour.getFirst()];
                    } else if (pos == tour.size()) {
                        delta = cost[tour.getLast()][candidate];
                    } else {
                        int prev = tour.get(pos - 1);
                        int next = tour.get(pos);
                        delta = cost[prev][candidate] + cost[candidate][next] - cost[prev][next];
                    }

                    if (delta < bestDelta) {
                        bestDelta = delta;
                        bestCity = candidate;
                        bestPos = pos;
                    }
                }
            }
            tour.add(bestPos, bestCity);
            visited[bestCity] = true;
        }
        return tour;
    }

    private List<Integer> improveWithRelocate(List<Integer> initialTour, double[][] cost) {
        List<Integer> tour = new ArrayList<>(initialTour);
        int n = tour.size();
        boolean improved = true;

        while (improved) {
            improved = false;
            double currentCost = pathCost(tour, cost);

            for (int i = 0; i < n; i++) {
                int node = tour.remove(i);
                for (int j = 0; j <= tour.size(); j++) {
                    if (j == i) continue;
                    tour.add(j, node);
                    double newCost = pathCost(tour, cost);
                    if (newCost + 1e-6 < currentCost) {
                        currentCost = newCost;
                        improved = true;
                        break;
                    }
                    tour.remove(j);
                }
                if (improved) break;
                tour.add(i, node);
            }
        }
        return tour;
    }

    private double pathCost(List<Integer> tour, double[][] cost) {
        double sum = 0.0;
        for (int i = 0; i < tour.size() - 1; i++) {
            sum += cost[tour.get(i)][tour.get(i + 1)];
        }
        return sum;
    }

    private RouteMetrics evaluateSequence(List<DeliveryCluster> ordered, double[][] costMatrix) {
        double drivingSec = 0.0;
        double serviceSec = 0.0;
        int pingPongs = 0;
        int switches = 0;

        Set<String> completedStreets = new HashSet<>();
        String activeStreet = ordered.isEmpty() ? "" : ordered.getFirst().segment().streetName();

        for (int i = 0; i < ordered.size(); i++) {
            DeliveryCluster curr = ordered.get(i);
            serviceSec += curr.totalServiceSeconds();

            if (i > 0) {
                DeliveryCluster prev = ordered.get(i - 1);
                drivingSec += costMatrix[prev.clusterIndex()][curr.clusterIndex()];

                String nextStreet = curr.segment().streetName();
                if (!nextStreet.equalsIgnoreCase(activeStreet)) {
                    switches++;
                    completedStreets.add(activeStreet.toLowerCase());
                    if (completedStreets.contains(nextStreet.toLowerCase())) {
                        pingPongs++;
                    }
                    activeStreet = nextStreet;
                }
            }
        }
        return new RouteMetrics(ordered, drivingSec, serviceSec, pingPongs, switches);
    }
}
