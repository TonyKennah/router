# Last-Mile Route Optimization Engine (Line-Graph ATSP)

![Java](https://img.shields.io/badge/Java-21%2B-ED8B00?logo=openjdk&logoColor=white)
![Maven](https://img.shields.io/badge/Maven-3.9%2B-C71A36?logo=apachemaven&logoColor=white)
![Dependencies](https://img.shields.io/badge/Runtime%20Dependencies-Zero-2ea44f)
![Data](https://img.shields.io/badge/Map%20Data-OpenStreetMap-7EBC6F?logo=openstreetmap&logoColor=white)
![Output](https://img.shields.io/badge/Export-GeoJSON%20RFC%207946-005eb8)

A **zero-dependency Java 21** geospatial routing engine built from first principles to solve a real-world last-mile parcel delivery failure observed on Liverpool's dense residential streets: **street ping-ponging** (bouncing back and forth between parallel roads instead of finishing a street in one pass), **illegal U-turns**, and **one-way violations**.

---

## 1. The Real-World Problem

Commercial routing engines frequently model parcel delivery as a classic vertex **Traveling Salesperson Problem (TSP)** over raw `(lat, lon)` coordinates. On dense UK terraced grids (such as Wavertree, Liverpool), naive point-to-point distance matrices break down in three predictable ways:

1. **Street Ping-Ponging** — Two houses 20 m apart across parallel back-alleys look "adjacent" in Euclidean space, causing the solver to abandon Street A mid-block, jump to Street B, and backtrack to Street A later.
2. **One-Way & Turn-Restriction Blindness** — Node-based distance matrices ignore directional road geometry, leading to illegal U-turns, wrong-way entries, and banned turns.
3. **Two-Way Street Splitting** — Treating opposing carriageways (`A → B` and `B → A`) of a residential street as independent stops forces the van to traverse the same block twice.

---

## 2. Architecture & Pipeline

Rather than wrapping an external routing API, the engine transforms raw OpenStreetMap (`.osm`) XML extracts into a **Directed Line Graph** and solves an **Asymmetric TSP (ATSP)** over physical street clusters:

```mermaid
flowchart LR
    OSM[".osm XML Extract"] --> Builder["OsmLineGraphBuilder<br/>(StAX + Line Graph)"]
    Builder --> Graph[("LineGraph<br/>DirectedSegments +<br/>TransitionEdges")]
    Graph --> Snapper["ParcelSnapper<br/>(Equirectangular Snap +<br/>osmWayId Clustering)"]
    Drops["Parcel Manifest"] --> Snapper
    Snapper --> Clusters["DeliveryClusters"]
    Graph --> Solver["AsymmetricRouteSolver<br/>(Dijkstra + Nearest Insertion + Or-Opt)"]
    Clusters --> Solver
    Solver --> Metrics["RouteMetrics<br/>(Ordered Legal Stops)"]
    Metrics --> Exporter["GeoJsonRouteExporter<br/>(Path Reconstruction)"]
    Exporter --> Out["target/wavertree-optimized.geojson"]
```

### A. Directed Line Graph Transformation (`OsmLineGraphBuilder`)

* **Zero-Dependency StAX Ingestion** — Streams `.osm` XML via `javax.xml.stream.XMLStreamReader`, extracting road centrelines, `oneway` tags (`yes`, `true`, `1`, `-1`), turn restriction relations (`no_*`, `only_*`), and building address polygons (computing geometric centroids).
* **Intersection Splitting** — Splits multi-block ways at shared intersection nodes into atomic `DirectedSegment` vertices, estimating traversal times by `highway` class (`primary`/`secondary`: `11.0 m/s`, `tertiary`/`unclassified`: `8.9 m/s`, `residential`: `7.5 m/s`, default: `5.0 m/s`).
* **U-Turns Excluded by Construction** — Connects road segments via legal `TransitionEdge` arcs. Direct U-turn transitions (`A → B` to `B → A`) are omitted from the adjacency list unless a dead-end cul-de-sac leaves no alternative (in which case a `30s` turnaround penalty applies).
* **Anti-Ping-Pong Friction** — Adds a tunable street-switch penalty (`STREET_SWITCH_PENALTY_SEC = 45.0s`) whenever transitioning between differently named streets, biasing the solver to finish a street in one sweep while still permitting globally optimal splits on long arterial roads.

### B. Physical-Way Spatial Clustering (`ParcelSnapper`)

* **Street-Aware Snapping** — Projects each delivery address onto the nearest non-`service` drivable segment within `45.0 m` using local equirectangular perpendicular distance, prioritising exact `addr:street` matches over raw proximity.
* **Park-and-Loop Aggregation** — Groups parcels sharing the same physical `osmWayId` into a single `DeliveryCluster` with combined service time:
  $$\text{ServiceTime} = 25.0\text{s} + (n \times 35.0\text{s})$$
  preventing two-way residential streets from being visited twice.

### C. Asymmetric Shortest-Path Matrix & ATSP Solver (`AsymmetricRouteSolver`)

* **Exact Asymmetric Cost Matrix** — Runs Dijkstra directly over the Directed Line Graph between every pair of active clusters, capturing directional asymmetries where $\text{Cost}(A \to B) \neq \text{Cost}(B \to A)$ caused by one-way streets and turn restrictions (with a `3600.0s` fallback for disconnected boundary edges).
* **Tour Construction & Local Search** — Builds an initial open tour via **Asymmetric Nearest-Insertion** (`buildNearestInsertionTour`) and refines it with **Or-Opt Relocate Local Search** (`improveWithRelocate`) to eliminate leftover street ping-pongs.
* **Baseline Comparison** — Includes `solveNaivePingPongBaseline` to benchmark straight-line nearest-neighbour routing against the Line-Graph ATSP solver on the exact same snapped street manifest.

### D. Interactive GeoJSON Visualization (`GeoJsonRouteExporter`)

* **Exact Path Reconstruction** — Runs `findShortestSegmentPath` across the Line Graph between consecutive stops and merges segment geometries without duplicate intersection vertices.
* **RFC 7946 Output** — Exports a `FeatureCollection` containing the continuous legal driving `LineString` (`#005eb8`) and numbered stop `Point` markers (`#d40511`) annotated with street name, parcel count, house numbers, and `oneWay` flag, ready to drop into [geojson.io](https://geojson.io). Also supports `exportNaiveSpiderweb` (`#e60000`) for side-by-side comparison.

---

## 3. Wavertree (Liverpool) Benchmark

Tested against an OpenStreetMap extract of Wavertree, Liverpool (`wavertree-patch.osm`: **1,467** directed road segments, **80** equal-priority parcel drops distributed across **20** named residential and one-way streets via `SyntheticManifestGenerator`):

| Metric | Naive Euclidean Nearest-Neighbour | Line-Graph ATSP Engine |
| :--- | :--- | :--- |
| **Execution Time** *(Parse + Dijkstra + ATSP)* | `< 50 ms` | `~210 ms` |
| **One-Way Violations / Illegal U-Turns** | Unchecked | `0` *(Structurally Forbidden)* |
| **Two-Way Street Duplicate Passes** | Frequent | `0` *(Clustered by `osmWayId`)* |
| **Street Ping-Pongs** *(20-Street Grid)* | `2` | `1` *(Long-arterial global optimum)* |

---

## 4. Project Structure

```text
src/
├── main/java/com/kennah/router/
│   ├── RouteOptimizerCli.java                  # CLI execution, 
│   ├── model/OsmModel.java                     # GeoPoint, HouseAddress, DirectedSegment, TransitionEdge, LineGraph
│   ├── graph/OsmLineGraphBuilder.java          # StAX .osm parser & Directed Line Graph builder
│   ├── snap/ParcelSnapper.java                 # Equirectangular street snapping & osmWayId clustering
│   ├── solver/AsymmetricRouteSolver.java       # Line-Graph Dijkstra, Nearest-Insertion & Or-Opt solver
│   ├── sim/SyntheticManifestGenerator.java     # Balanced multi-street parcel manifest generator
│   └── export/GeoJsonRouteExporter.java        # RFC 7946 GeoJSON route & stop-pin exporter
└── test/
    ├── java/com/kennah/router/
    │   ├── LineGraphSmokeTest.java             # OSM ingestion & graph sanity check
    │   ├── WavertreeRoutingComparisonTest.java # Real house-address manifest comparison
    │   └── MultiStreetManifestBenchmarkTest.java # 20-street benchmark + GeoJSON export
    └── resources/
        └── wavertree-patch.osm                 # Real Wavertree, Liverpool OSM extract
```

---

## 5. Getting Started

### Prerequisites

* **Java 21+**
* **Maven 3.9+**

### Build & Run Tests

```bash
mvn test
```

Running the test suite executes all benchmarks and writes the interactive route map to:

```text
target/wavertree-optimized.geojson
```

Open that file in [geojson.io](https://geojson.io) (or any GeoJSON viewer) to inspect the legal driving path and numbered stop sequence on the Wavertree street grid.

<img width="3277" height="1775" alt="image" src="https://github.com/user-attachments/assets/c9981bb1-922d-49f2-ba62-5abd5f6d6597" />

Frontend allows opening route in google maps (see [Blog](https://blog.pluckier.co.uk/blog/last-mile/))
<img width="3647" height="1762" alt="image" src="https://github.com/user-attachments/assets/c23cdfa6-a64f-43b6-969a-3d67ec465d6c" />


mvn test runs automated JUnit 5 verification suite (LineGraphSmokeTest, WavertreeRoutingComparisonTest, and MultiStreetManifestBenchmarkTest) to prove the parser, turn restrictions, and solver math stay green whenever the code changes.


```bash
mvn compile exec:java -Dexec.mainClass="com.kennah.router.RouteOptimizerCli" -Dexec.args="src/test/resources/wavertree-patch.osm 80 20" 
```
runs the production CLI application (RouteOptimizerCli) against any external .osm file, parcel count, and street count you pass in—without touching test code or recompiling.

[Blog](https://blog.pluckier.co.uk/blog/last-mile/)
