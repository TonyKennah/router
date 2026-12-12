package com.kennah.router;

import com.kennah.router.graph.OsmLineGraphBuilder;
import com.kennah.router.model.OsmModel.LineGraph;
import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class LineGraphSmokeTest {

    @Test
    void parsesWavertreeOsmDataCleanly() throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/wavertree-patch.osm")) {
            assertNotNull(is, "Place wavertree-patch.osm inside src/test/resources/");

            LineGraph graph = new OsmLineGraphBuilder().build(is);

            System.out.println("Directed street segments: " + graph.segments().size());
            System.out.println("Extracted house addresses: " + graph.addresses().size());
            System.out.println("Graph transition nodes:    " + graph.adjacencyList().size());

            assertFalse(graph.segments().isEmpty());
        }
    }
}
