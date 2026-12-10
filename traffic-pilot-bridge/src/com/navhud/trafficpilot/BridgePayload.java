package com.navhud.trafficpilot;

import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;

/** Numeric-only IPC schema. It never invents or refreshes the SDK request timestamp. */
public final class BridgePayload {
    public static final int MAX_PHASES = 4;
    public static final int MAX_PAYLOAD_BYTES = 4096;

    private BridgePayload() {}

    public static String encode(LightInfoResult result, long elapsedMs, long wallMs) {
        if (result == null) return invalid(1, 0L, elapsedMs, wallMs);
        StringBuilder out = header(result.status, result.lastReqTime, elapsedMs, wallMs);
        CrossTli cross = result.status == 0 && result.crossTlis != null
                && result.crossTlis.length > 0 ? result.crossTlis[0] : null;
        if (cross == null) return out.append("null}").toString();
        int speedLimit = cross.spdLimit >= 1 && cross.spdLimit <= 200 ? cross.spdLimit : -1;
        boolean hasPhase = false;
        if (cross.phases != null) {
            for (int i = 0; i < Math.min(cross.phases.length, MAX_PHASES); i++) {
                if (cross.phases[i] != null) { hasPhase = true; break; }
            }
        }
        if (!hasPhase && speedLimit < 0) return out.append("null}").toString();
        out.append("{\"lon_e7\":").append(cross.lon)
                .append(",\"lat_e7\":").append(cross.lat)
                .append(",\"dist_m\":").append(cross.dist)
                .append(",\"in_angle\":").append(cross.inAngle)
                .append(",\"spd_limit_kph\":").append(speedLimit)
                .append(",\"phases\":[");
        boolean comma = false;
        if (cross.phases != null) {
            for (int i = 0; i < Math.min(cross.phases.length, MAX_PHASES); i++) {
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
        return out.append("]}}").toString();
    }

    public static String invalid(int status, long lastReqMs, long elapsedMs, long wallMs) {
        return header(status, lastReqMs, elapsedMs, wallMs).append("null}").toString();
    }

    private static StringBuilder header(int status, long lastReqMs, long elapsedMs, long wallMs) {
        return new StringBuilder(768).append("{\"v\":1,\"sent_elapsed_ms\":")
                .append(elapsedMs).append(",\"sent_wall_ms\":").append(wallMs)
                .append(",\"sdk_status\":").append(status)
                .append(",\"source_last_req_ms\":").append(lastReqMs)
                .append(",\"cross\":");
    }
}
