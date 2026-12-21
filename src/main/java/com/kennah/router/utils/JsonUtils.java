package com.kennah.router.utils;

import com.kennah.router.RouteServer.GeoPoint;

import uk.co.pluckier.router.RouteServer.GeoPoint;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JsonUtils{

    public static String extractJsonString(String json, String key) {
        String search = "\"" + key + "\"";
        int keyIdx = json.indexOf(search);
        if (keyIdx == -1) return null;

        int colonIdx = json.indexOf(':', keyIdx + search.length());
        if (colonIdx == -1) return null;

        int startQuote = json.indexOf('"', colonIdx + 1);
        if (startQuote == -1) return null;

        StringBuilder sb = new StringBuilder();
        boolean escaping = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaping) {
                switch (c) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        }
                    }
                    default -> sb.append(c);
                }
                escaping = false;
            } else if (c == '\\') {
                escaping = true;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }


    public static List<String> extractJsonStringArray(String json, String key) {
        List<String> items = new ArrayList<>();
        Pattern arrPattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL);
        Matcher arrMatcher = arrPattern.matcher(json);
        if (!arrMatcher.find()) return items;

        Matcher itemMatcher = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(arrMatcher.group(1));
        while (itemMatcher.find()) {
            items.add(itemMatcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\").trim());
        }
        return items;
    }

    public static String buildResponseJson(
            long solveTimeMs,
            List<GeoPoint> orderedStops,
            List<String> unresolved,
            List<String> googleMapsLegs
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"solveTimeMs\":").append(solveTimeMs).append(",\"orderedStops\":[");
        for (int i = 0; i < orderedStops.size(); i++) {
            GeoPoint p = orderedStops.get(i);
            if (i > 0) sb.append(",");
            sb.append("{")
                    .append("\"stopNumber\":").append(i + 1).append(",")
                    .append("\"address\":\"").append(escapeJson(p.address())).append("\",")
                    .append("\"street\":\"").append(escapeJson(p.street())).append("\",")
                    .append("\"lat\":").append(String.format(Locale.US, "%.6f", p.lat())).append(",")
                    .append("\"lon\":").append(String.format(Locale.US, "%.6f", p.lon()))
                    .append("}");
        }
        sb.append("],\"unresolved\":[");
        for (int i = 0; i < unresolved.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(escapeJson(unresolved.get(i))).append("\"");
        }
        sb.append("],\"googleMapsLegs\":[");
        for (int i = 0; i < googleMapsLegs.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(escapeJson(googleMapsLegs.get(i))).append("\"");
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}