Last-Mile Route Optimization Engine (Line-Graph ATSP)

A zero-dependency Java 21 geospatial routing engine designed to solve a real-world last-mile logistics failure observed while delivering parcels in Liverpool: street ping-ponging (bouncing back and forth between parallel residential streets instead of completing a street in a single pass), illegal one-way routing, and costly U-turns.

1. The Real-World Problem

Standard commercial routing engines frequently treat last-mile parcel delivery as a classic Vertex Traveling Salesperson Problem (TSP) over raw GPS coordinates (lat, lon). On dense UK residential grids (such as Liverpool's terraced streets), naive point-to-point optimization fails in three predictable ways:
1. Street Ping-Ponging: Two houses 20 meters apart across parallel back-alleys look "adjacent" in Euclidean space, causing the solver to abandon Street A mid-block, jump to Street B, and backtrack to Street A later.
2. One-Way & Turn-Restriction Blindness: Standard node-based distance matrices under-penalize illegal U-turns, one-way violations, and right-hand turns across oncoming UK traffic.
3. Two-Way Street Splitting: Treating opposing directions (A -> B and B -> A) of a residential terraced street as independent drop targets forces the van to traverse the same block twice.

2. Architectural Solution

Rather than wrapping a third-party routing API, this engine models the road network from first principles using OpenStreetMap (OSM) data and Graph Theory:

A. Directed Line Graph Transformation (OsmLineGraphBuilder)

• Zero-Dependency StAX Ingestion: Streams .osm XML extracts using javax.xml.stream.XMLStreamReader with minimal heap allocation, extracting road centerlines, oneway tags (yes, -1), explicit restriction relations (no_u_turn, no_left_turn, only_*), and building address polygons (computing geometric centroids).
• Intersection Splitting: Splits multi-block roads at shared intersection nodes into atomic DirectedSegments.
• U-Turns Excluded by Construction: Converts road segments into vertices of a Directed Line Graph where edges represent legal intersection transitions. U-turn transitions (A->B to B->A) are structurally omitted from the adjacency list unless a dead-end cul-de-sac strictly requires a turnaround.
• Anti-Ping-Pong Friction Penalties: Applies a tunable street-switch penalty (45s) when transitioning across named streets—strongly biasing the solver to complete a street while still allowing globally optimal splits on long arterial roads (e.g., Picton Road or Long Lane).

B. Physical-Way Spatial Clustering (ParcelSnapper)

• Projects each delivery address onto its nearest drivable road centerline using local equirectangular perpendicular distance, prioritizing exact addr:street matches and filtering out non-delivery service alleys.
• Groups equal-priority parcels by physical road segment (osmWayId) into a single DeliveryCluster with aggregated park-and-loop service time (parkOverhead + n * dropTime), preventing two-way terraced streets from splitting into duplicate visits.

C. Asymmetric Shortest-Path Matrix & ATSP Solver (AsymmetricRouteSolver)

• Exact Asymmetric Cost Matrix: Runs Dijkstra directly over the Directed Line Graph between active clusters, producing an N × N travel-time matrix where \(\text{Cost}(A \to B) \neq \text{Cost}(B \to A)\) due to one-way grids and turn penalties.
• Combinatorial Optimization: Constructs an initial tour via Asymmetric Nearest-Insertion and polishes it with Or-Opt (Relocate) Local Search.

D. Interactive GeoJSON Visualization (GeoJsonRouteExporter)

• Reconstructs the exact segment-by-segment legal driving path across the Line Graph and exports RFC 7946 .geojson files with numbered stop markers and parcel metadata for visual inspection in geojson.io.

3. Wavertree (Liverpool) Benchmark Results

Tested against a real OpenStreetMap extract of Wavertree, Liverpool (1,467 directed road segments, 80 equal-priority parcel drops distributed across 20 named residential and one-way streets):

Metric	Naive Euclidean Nearest-Neighbor	Line-Graph ATSP Engine
Execution Time (Parse + Dijkstra + ATSP)
	< 50 ms	~210 ms
One-Way Violations / Illegal U-Turns
	Unchecked	0 (Structurally Forbidden)
Two-Way Street Duplicate Passes
	Frequent	0 (Clustered by osmWayId)
Street Ping-Pongs (20-Street Grid)
	2	1 (Long-arterial global optimum)


4. Project Structure & Running Locally

Show Code
Download diagram SVG

Build & Run Tests

Requires Java 21+ and Maven 3.9+:
bash
mvn test
Use code with caution.
Running the test suite executes all benchmarks and writes the interactive route map to:
target/wavertree-optimized.geojson