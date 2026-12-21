package com.kennah.router.utils;

import com.kennah.router.RouteServer.GeoPoint;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class GoogleMapsLinkBuilder {

    private static final int DEFAULT_MAX_STOPS_PER_LEG = 10;

    private GoogleMapsLinkBuilder() {}

    public static List<String> buildLegs(List<GeoPoint> stops) {
        return buildLegs(stops, DEFAULT_MAX_STOPS_PER_LEG, "Liverpool, UK");
    }

    public static List<String> buildLegs(List<GeoPoint> stops, int maxStopsPerLeg, String defaultArea) {
        List<String> urls = new ArrayList<>();
        int idx = 0;

        while (idx < stops.size() - 1) {
            int endIdx = Math.min(idx + maxStopsPerLeg - 1, stops.size() - 1);
            GeoPoint origin = stops.get(idx);
            GeoPoint destination = stops.get(endIdx);

            StringBuilder sb = new StringBuilder();
            sb.append("https://www.")
              .append("google.com")
              .append("/maps/dir/?api=1")
              .append("&origin=").append(encodeAddress(origin, defaultArea))
              .append("&destination=").append(encodeAddress(destination, defaultArea))
              .append("&travelmode=driving");

            if (endIdx - idx > 1) {
                sb.append("&waypoints=");
                for (int w = idx + 1; w < endIdx; w++) {
                    if (w > idx + 1) sb.append("%7C");
                    sb.append(encodeAddress(stops.get(w), defaultArea));
                }
            }
            urls.add(sb.toString());
            idx = endIdx;
        }
        return urls;
    }

    private static String encodeAddress(GeoPoint point, String defaultArea) {
        String addr = point.address();
        if (defaultArea != null && !defaultArea.isBlank()
                && !addr.toLowerCase(Locale.UK).contains("liverpool")) {
            addr = addr + ", " + defaultArea;
        }
        return URLEncoder.encode(addr, StandardCharsets.UTF_8);
    }
}
