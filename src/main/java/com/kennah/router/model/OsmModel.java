package com.kennah.router.model;

import java.util.List;
import java.util.Map;

public final class OsmModel {

    public record GeoPoint(double lat, double lon) {
        public double distanceMetersTo(GeoPoint other) {
            final double R = 6371000.0; // Earth radius in meters
            double dLat = Math.toRadians(other.lat - this.lat);
            double dLon = Math.toRadians(other.lon - this.lon);
            double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                     + Math.cos(Math.toRadians(this.lat)) * Math.cos(Math.toRadians(other.lat))
                     * Math.sin(dLon / 2) * Math.sin(dLon / 2);
            return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        }
    }

    public record HouseAddress(
        long osmId,
        String houseNumber,
        String streetName,
        GeoPoint centroid
    ) {}

    public record DirectedSegment(
        long segmentId,
        long osmWayId,
        String streetName,
        String highwayType,
        long fromNodeId,
        long toNodeId,
        List<GeoPoint> geometry,
        double lengthMeters,
        double baseDriveSeconds,
        boolean isOneWay
    ) {}

    public record TransitionEdge(
        long fromSegmentId,
        long toSegmentId,
        double transitionSeconds, // Includes turn & street-change penalties
        boolean isStreetChange
    ) {}

    public record LineGraph(
        List<DirectedSegment> segments,
        Map<Long, List<TransitionEdge>> adjacencyList,
        List<HouseAddress> addresses
    ) {}
}
