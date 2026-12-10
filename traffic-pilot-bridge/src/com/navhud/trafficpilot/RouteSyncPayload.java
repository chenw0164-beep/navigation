package com.navhud.trafficpilot;

import com.xlsyn.light.bean.LLPoint;

/**
 * Strict numeric parser for the companion route-sync JSON written by HarmonyOS Navigation:
 * {"route_v":1,"rev":7,"active":1,"updated_wall_ms":...,"coord":0,"pts":[lon_e7,lat_e7,...]}
 * Never allocates unbounded memory; enforces liblight.so's [2..2000] point range and coordType [0..2].
 */
public final class RouteSyncPayload {
    public static final int MAX_BYTES = 65536;
    public static final int MIN_POINTS = 2;
    public static final int MAX_POINTS = 2000;
    public static final long MAX_ROUTE_AGE_MS = 7200000L; // 2 hours staleness safety cap

    public final long rev;
    public final boolean active;
    public final long updatedWallMs;
    public final int coordType;
    public final LLPoint[] points;

    private RouteSyncPayload(long rev, boolean active, long updatedWallMs, int coordType, LLPoint[] points) {
        this.rev = rev;
        this.active = active;
        this.updatedWallMs = updatedWallMs;
        this.coordType = coordType;
        this.points = points;
    }

    public static RouteSyncPayload parse(String text) {
        if (text == null || text.length() < 16 || text.length() > MAX_BYTES) return null;
        Long routeV = readLongField(text, "\"route_v\"");
        Long rev = readLongField(text, "\"rev\"");
        Long active = readLongField(text, "\"active\"");
        Long updatedWall = readLongField(text, "\"updated_wall_ms\"");
        Long coord = readLongField(text, "\"coord\"");
        if (routeV == null || routeV.longValue() != 1L || rev == null || rev.longValue() < 0L
                || active == null || (active.longValue() != 0L && active.longValue() != 1L)
                || updatedWall == null || updatedWall.longValue() < 0L
                || coord == null || coord.longValue() < 0L || coord.longValue() > 2L) {
            return null;
        }
        boolean isActive = active.longValue() == 1L;
        if (!isActive) {
            return new RouteSyncPayload(rev.longValue(), false, updatedWall.longValue(),
                    (int) coord.longValue(), new LLPoint[0]);
        }
        LLPoint[] parsed = parsePoints(text);
        if (parsed == null || parsed.length < MIN_POINTS || parsed.length > MAX_POINTS) {
            return null;
        }
        return new RouteSyncPayload(rev.longValue(), true, updatedWall.longValue(),
                (int) coord.longValue(), parsed);
    }

    private static Long readLongField(String text, String key) {
        int pos = text.indexOf(key);
        if (pos < 0) return null;
        int i = pos + key.length();
        int len = text.length();
        while (i < len && isSpace(text.charAt(i))) i++;
        if (i >= len || text.charAt(i) != ':') return null;
        i++;
        while (i < len && isSpace(text.charAt(i))) i++;
        int start = i;
        if (i < len && text.charAt(i) == '-') i++;
        int digits = i;
        while (i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9') i++;
        if (i == digits) return null;
        try {
            return Long.valueOf(Long.parseLong(text.substring(start, i)));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static LLPoint[] parsePoints(String text) {
        int keyPos = text.indexOf("\"pts\"");
        if (keyPos < 0) return null;
        int i = keyPos + 5;
        int len = text.length();
        while (i < len && isSpace(text.charAt(i))) i++;
        if (i >= len || text.charAt(i) != ':') return null;
        i++;
        while (i < len && isSpace(text.charAt(i))) i++;
        if (i >= len || text.charAt(i) != '[') return null;
        i++;
        int[] raw = new int[MAX_POINTS * 2];
        int count = 0;
        while (i < len) {
            while (i < len && isSpace(text.charAt(i))) i++;
            if (i >= len) return null;
            char c = text.charAt(i);
            if (c == ']') break;
            if (count > 0) {
                if (c != ',') return null;
                i++;
                while (i < len && isSpace(text.charAt(i))) i++;
            }
            if (count >= raw.length) return null;
            int start = i;
            if (i < len && text.charAt(i) == '-') i++;
            int digits = i;
            while (i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9') i++;
            if (i == digits) return null;
            long val;
            try {
                val = Long.parseLong(text.substring(start, i));
            } catch (NumberFormatException ignored) {
                return null;
            }
            if (val < -1800000000L || val > 1800000000L) return null;
            raw[count++] = (int) val;
        }
        if (i >= len || text.charAt(i) != ']' || (count & 1) != 0) return null;
        int pairCount = count >> 1;
        if (pairCount < MIN_POINTS || pairCount > MAX_POINTS) return null;
        LLPoint[] out = new LLPoint[pairCount];
        for (int p = 0; p < pairCount; p++) {
            int lon = raw[p * 2];
            int lat = raw[p * 2 + 1];
            if (lat < -900000000 || lat > 900000000 || (lon == 0 && lat == 0)) return null;
            out[p] = new LLPoint(lon, lat);
        }
        return out;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }
}
