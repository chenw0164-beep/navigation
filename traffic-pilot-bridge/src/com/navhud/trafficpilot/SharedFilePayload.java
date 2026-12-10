package com.navhud.trafficpilot;

import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;

/**
 * Strict numeric allowlist for shared_v=2.
 * Exports primary crossing plus up to 3 upcoming crossings (crossTlis[1..3]) with GCJ-02 e7
 * coordinates, in_angle, light_type and user_pref so HarmonyOS Navigation can spatially match
 * and pre-judge intersections along the active AMap navigation route. Account fields and raw
 * SDK JSON never leave this encoder.
 */
public final class SharedFilePayload {
    public static final int MAX_NEXT_CROSSINGS = 3;
    public static final int MAX_CROSS_JSON_CHARS = 3400;

    private SharedFilePayload() {}

    public static String cross(LightInfoResult result) {
        if (result == null || result.status != 0 || result.crossTlis == null || result.crossTlis.length == 0) {
            return null;
        }
        String primary = encodeSingle(result.crossTlis[0], false);
        if (primary == null) return null;

        StringBuilder nxt = null;
        int nextCount = 0;
        int limitIdx = Math.min(result.crossTlis.length, 1 + MAX_NEXT_CROSSINGS);
        for (int i = 1; i < limitIdx; i++) {
            String item = encodeSingle(result.crossTlis[i], true);
            if (item == null) continue;
            int projected = primary.length() + (nxt == null ? 9 : nxt.length() + 1) + item.length() + 1;
            if (projected > MAX_CROSS_JSON_CHARS) break;
            if (nxt == null) {
                nxt = new StringBuilder(512).append(",\"nxt\":[");
            } else {
                nxt.append(',');
            }
            nxt.append(item);
            nextCount++;
        }
        if (nextCount == 0 || nxt == null) {
            return primary;
        }
        // Splice "nxt":[...] right before primary's closing brace.
        return new StringBuilder(primary.length() + nxt.length() + 1)
                .append(primary, 0, primary.length() - 1)
                .append(nxt).append("]}").toString();
    }

    private static String encodeSingle(CrossTli cross, boolean requirePhase) {
        if (cross == null) return null;
        int limit = cross.spdLimit >= 1 && cross.spdLimit <= 200 ? cross.spdLimit : -1;
        boolean phasePresent = false;
        if (cross.phases != null) {
            for (int i = 0; i < Math.min(cross.phases.length, 4); i++) {
                if (cross.phases[i] != null) {
                    phasePresent = true;
                    break;
                }
            }
        }
        if (requirePhase ? !phasePresent : (!phasePresent && limit < 0)) return null;
        int dist = Math.max(0, Math.min(cross.dist, 10000));
        int inAngle = cross.inAngle >= -1 && cross.inAngle <= 360 ? cross.inAngle : -1;
        int lightType = cross.lightType >= 0 && cross.lightType <= 100 ? cross.lightType : 0;
        int userPref = cross.userPref >= 0 && cross.userPref <= 10 ? cross.userPref : 0;
        StringBuilder out = new StringBuilder(512)
                .append("{\"lon_e7\":").append(cross.lon)
                .append(",\"lat_e7\":").append(cross.lat)
                .append(",\"dist_m\":").append(dist)
                .append(",\"in_angle\":").append(inAngle)
                .append(",\"light_type\":").append(lightType)
                .append(",\"user_pref\":").append(userPref)
                .append(",\"spd_limit_kph\":").append(limit)
                .append(",\"phases\":[");
        boolean comma = false;
        if (cross.phases != null) {
            for (int i = 0; i < Math.min(cross.phases.length, 4); i++) {
                LightPhase phase = cross.phases[i];
                if (phase == null) continue;
                if (comma) out.append(',');
                comma = true;
                out.append("{\"dir\":").append(phase.flowDir)
                        .append(",\"cur\":").append(phase.curState)
                        .append(",\"next\":").append(phase.nextState)
                        .append(",\"cur_end_ms\":").append(phase.curEndTime)
                        .append(",\"next_end_ms\":").append(phase.nextEndTime).append('}');
            }
        }
        return out.append("]}").toString();
    }
}
