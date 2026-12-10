package com.navhud.trafficpilot;

/** Pure lease/serialization policy; callers persist the three state fields before publishing valid data. */
public final class SharedFileLease {
    public static final long MAX_AGE_MS = 5000L;
    public static final long RENEW_INTERVAL_MS = 1900L;
    public static final long MAX_LIVE_BATCH_MS = 180000L;
    public static final long MAX_STAMP_JITTER_MS = 60000L;
    public static final int MAX_BYTES = 4096;
    private static final long MAX_SAFE_STAMP = 9007199254740991L;
    private static final String CUR_END_KEY = "\"cur_end_ms\":";
    private static final String NEXT_END_KEY = "\"next_end_ms\":";
    private static final String SPD_LIMIT_KEY = "\"spd_limit_kph\":";
    public enum Reason {
        FRESH, SAME_SOURCE_EXPIRED, SOURCE_EXPIRED, SDK_ERROR, NO_USABLE_CROSS, BAD_SOURCE,
        SOURCE_REGRESSED, CLOCK_INVALID, BASELINE, STOP, PERSIST_ERROR
    }
    private long stamp;
    private long rawStamp;
    private long firstMono;
    private long firstWall;
    private long batchStartMono;
    private long batchStartWall;
    private int status = 2;
    private String cross;
    private String lastValidCross;
    private String batchBaselineCross;
    private Reason reason = Reason.BASELINE;
    private boolean repeated;

    public SharedFileLease(long savedStamp, long savedMono, long savedWall) {
        stamp = Math.max(0L, savedStamp);
        rawStamp = 0L;
        firstMono = savedMono;
        firstWall = savedWall;
        batchStartMono = savedMono;
        batchStartWall = savedWall;
    }

    /** Re-anchor persisted monotonic/wall timestamps after a device or Android container reboot. */
    public static SharedFileLease fromPersisted(long savedStamp, long savedMono, long savedWall,
                                                long nowMono, long nowWall) {
        long cleanStamp = Math.max(0L, savedStamp);
        if (cleanStamp <= 0L) {
            return new SharedFileLease(0L, -1L, 0L);
        }
        long cleanMono = (savedMono < 0L || (nowMono >= 0L && savedMono > nowMono)) ? 0L : savedMono;
        long cleanWall = savedWall;
        if (cleanWall < 1L || (nowWall >= 1L && cleanWall > nowWall)) {
            cleanWall = Math.max(1L, nowWall);
        }
        return new SharedFileLease(cleanStamp, cleanMono, cleanWall);
    }
    public long sourceStamp() { return stamp; }
    public long firstElapsed() { return firstMono; }
    public long firstWall() { return firstWall; }

    public void observe(String safeCross, int sdkStatus, long requestStamp, long observedMono, long observedWall) {
        observe(safeCross, sdkStatus, requestStamp, observedMono, observedWall, false);
    }

    public void observe(String safeCross, int sdkStatus, long requestStamp, long observedMono, long observedWall,
                        boolean blocked) {
        if (blocked || sdkStatus != 0 || requestStamp <= 0L || requestStamp > MAX_SAFE_STAMP || safeCross == null) {
            // Preserve the original protocol status, even when a baseline block
            // coincides with an SDK error. Diagnose from the unmodified inputs.
            status = blocked ? 2 : (sdkStatus == 0 ? 1 : sdkStatus);
            if (sdkStatus != 0) reason = Reason.SDK_ERROR;
            else if (safeCross == null) reason = Reason.NO_USABLE_CROSS;
            else if (requestStamp <= 0L || requestStamp > MAX_SAFE_STAMP) reason = Reason.BAD_SOURCE;
            else reason = Reason.BASELINE;
            cross = null;
            lastValidCross = null;
            batchBaselineCross = null;
            return;
        }
        boolean reappeared = lastValidCross == null;
        boolean semanticChanged = batchBaselineCross == null || !sameSemanticCross(batchBaselineCross, safeCross);
        boolean newSdkBatch = rawStamp <= 0L || requestStamp > rawStamp;
        boolean grossRegression = rawStamp > 0L && requestStamp < rawStamp
                && (rawStamp - requestStamp) > MAX_STAMP_JITTER_MS;
        if (grossRegression && !semanticChanged && !reappeared) {
            status = 2;
            cross = null;
            reason = Reason.SOURCE_REGRESSED;
            return;
        }
        if (newSdkBatch || semanticChanged || reappeared) {
            long nextStamp = requestStamp > stamp ? requestStamp : stamp + 1L;
            if (nextStamp > MAX_SAFE_STAMP) {
                status = 2;
                cross = null;
                reason = Reason.BAD_SOURCE;
                return;
            }
            if (newSdkBatch) rawStamp = requestStamp;
            stamp = nextStamp;
            firstMono = observedMono;
            firstWall = observedWall;
            batchStartMono = observedMono;
            batchStartWall = observedWall;
            repeated = false;
            status = 0;
            cross = safeCross;
            lastValidCross = safeCross;
            batchBaselineCross = safeCross;
            reason = Reason.FRESH;
            return;
        }
        // Same SDK batch and semantically unchanged crossing (ignoring +/-500ms cur/next_end_ms jitter
        // and minor lastReqTime oscillation): periodically renew the 5s wire lease every ~2s while live,
        // strictly bounded by MAX_LIVE_BATCH_MS (180s) and live phase/limit content.
        boolean withinCap = batchStartMono >= 0L && batchStartWall > 0L
                && observedMono >= batchStartMono && (observedMono - batchStartMono) < MAX_LIVE_BATCH_MS
                && observedWall >= batchStartWall && (observedWall - batchStartWall) < MAX_LIVE_BATCH_MS;
        if (withinCap && hasLiveContent(safeCross, observedWall)) {
            status = 0;
            cross = safeCross;
            lastValidCross = safeCross;
            reason = Reason.FRESH;
            boolean dueForRenewal = observedMono > firstMono
                    && ((observedMono - firstMono) >= RENEW_INTERVAL_MS
                        || (observedWall >= firstWall && (observedWall - firstWall) >= RENEW_INTERVAL_MS));
            if (dueForRenewal && stamp + 1L <= MAX_SAFE_STAMP) {
                stamp = stamp + 1L;
                firstMono = observedMono;
                firstWall = observedWall;
                repeated = false;
            } else {
                repeated = true;
            }
            return;
        }
        repeated = true;
        status = 0;
        cross = safeCross;
        reason = Reason.FRESH;
    }

    public void invalidate() {
        status = 2;
        cross = null;
        lastValidCross = null;
        batchBaselineCross = null;
        reason = Reason.STOP;
    }

    public String record(long nowMono, long nowWall) {
        return record(nowMono, nowWall, null);
    }

    public String record(long nowMono, long nowWall, String routeSyncJson) {
        long age = nowMono - firstMono;
        boolean clocksUsable = firstMono >= 0L && firstWall > 0L && age >= 0L
                && nowWall >= firstWall && firstWall <= 9007199254735991L
                && batchStartMono >= 0L && batchStartWall > 0L
                && nowMono >= batchStartMono && nowWall >= batchStartWall;
        boolean batchExpired = clocksUsable
                && ((nowMono - batchStartMono) >= MAX_LIVE_BATCH_MS
                    || (nowWall - batchStartWall) >= MAX_LIVE_BATCH_MS);
        boolean valid = status == 0 && cross != null && stamp > 0L && clocksUsable
                && !batchExpired && age < MAX_AGE_MS && (nowWall - firstWall) < MAX_AGE_MS;
        Reason atPublish = reason;
        if (status == 0 && !valid) {
            if (!clocksUsable) atPublish = Reason.CLOCK_INVALID;
            else atPublish = (repeated || batchExpired) ? Reason.SAME_SOURCE_EXPIRED : Reason.SOURCE_EXPIRED;
        }
        return encode(valid ? 0 : (status == 0 ? 1 : status), valid ? cross : null, atPublish,
                stamp, firstMono, firstWall, nowWall, valid ? age : -1L,
                valid ? firstWall + MAX_AGE_MS : 0L, routeSyncJson);
    }

    private static boolean sameSemanticCross(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        int ia = 0;
        int ib = 0;
        int la = a.length();
        int lb = b.length();
        while (ia < la && ib < lb) {
            int keyLen = 0;
            if (a.startsWith(CUR_END_KEY, ia) && b.startsWith(CUR_END_KEY, ib)) {
                keyLen = CUR_END_KEY.length();
            } else if (a.startsWith(NEXT_END_KEY, ia) && b.startsWith(NEXT_END_KEY, ib)) {
                keyLen = NEXT_END_KEY.length();
            }
            if (keyLen > 0) {
                ia += keyLen;
                ib += keyLen;
                int ea = scanIntEnd(a, ia);
                int eb = scanIntEnd(b, ib);
                if (ea == ia || eb == ib) return false;
                try {
                    long va = Long.parseLong(a.substring(ia, ea));
                    long vb = Long.parseLong(b.substring(ib, eb));
                    if (va <= 0L && vb <= 0L) {
                        // Both absent/zero.
                    } else if (va > 0L && vb > 0L) {
                        long diff = va >= vb ? va - vb : vb - va;
                        if (diff > 500L) return false;
                    } else {
                        return false;
                    }
                } catch (NumberFormatException ignored) {
                    return false;
                }
                ia = ea;
                ib = eb;
            } else {
                if (a.charAt(ia) != b.charAt(ib)) return false;
                ia++;
                ib++;
            }
        }
        return ia == la && ib == lb;
    }

    private static boolean hasLiveContent(String cross, long observedWall) {
        int limIdx = cross.indexOf(SPD_LIMIT_KEY);
        if (limIdx >= 0) {
            int vs = limIdx + SPD_LIMIT_KEY.length();
            int ve = scanIntEnd(cross, vs);
            if (ve > vs) {
                try {
                    if (Long.parseLong(cross.substring(vs, ve)) > 0L) return true;
                } catch (NumberFormatException ignored) { /* Ignore malformed number. */ }
            }
        }
        return hasFutureTimestamp(cross, CUR_END_KEY, observedWall)
                || hasFutureTimestamp(cross, NEXT_END_KEY, observedWall);
    }

    private static boolean hasFutureTimestamp(String cross, String key, long observedWall) {
        int pos = 0;
        while (true) {
            int idx = cross.indexOf(key, pos);
            if (idx < 0) return false;
            int vs = idx + key.length();
            int ve = scanIntEnd(cross, vs);
            if (ve > vs) {
                try {
                    if (Long.parseLong(cross.substring(vs, ve)) > observedWall) return true;
                } catch (NumberFormatException ignored) { /* Continue scanning. */ }
            }
            pos = ve > vs ? ve : vs;
        }
    }

    private static int scanIntEnd(String text, int start) {
        int i = start;
        int len = text.length();
        if (i < len && text.charAt(i) == '-') i++;
        int digitsStart = i;
        while (i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9') i++;
        return i == digitsStart ? start : i;
    }

    public String invalid(long nowWall) {
        return invalid(nowWall, Reason.STOP, null);
    }

    public String invalid(long nowWall, Reason cause) {
        return invalid(nowWall, cause, null);
    }

    public String invalid(long nowWall, Reason cause, String routeSyncJson) {
        return encode(2, null, cause, stamp, firstMono, firstWall, nowWall, -1L, 0L, routeSyncJson);
    }

    private static String encode(int status, String safeCross, Reason cause, long source, long mono, long wall,
                                 long publishedWall, long age, long deadline, String routeSyncJson) {
        StringBuilder out = new StringBuilder(1024).append("{\"shared_v\":2,\"v\":1,\"sent_elapsed_ms\":")
                .append(mono).append(",\"sent_wall_ms\":").append(wall)
                .append(",\"published_wall_ms\":").append(publishedWall)
                .append(",\"source_age_at_publish_ms\":").append(age)
                .append(",\"source_deadline_wall_ms\":").append(deadline)
                .append(",\"sdk_status\":").append(status)
                .append(",\"writer_reason\":\"").append(cause.name()).append('"')
                .append(",\"source_last_req_ms\":").append(source);
        if (routeSyncJson != null && !routeSyncJson.isEmpty()) {
            out.append(",\"route_sync\":").append(routeSyncJson);
        }
        return out.append(",\"cross\":").append(safeCross == null ? "null" : safeCross).append('}').toString();
    }
}
