package com.example.myapplication;

import com.navhud.trafficpilot.BridgePayload;
import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;

/** Synthetic vendor bean input passed through the actual production bridge encoder. */
public final class TrafficPilotPayloadFixture {
    private TrafficPilotPayloadFixture() {}

    public static String normal() {
        final long wall = 1790000000000L;
        LightPhase left = new LightPhase();
        left.flowDir = 1; left.curState = 1; left.nextState = 2;
        left.curEndTime = wall + 20000L; left.nextEndTime = wall + 50000L;
        LightPhase straight = new LightPhase();
        straight.flowDir = 2; straight.curState = 2; straight.nextState = 1;
        straight.curEndTime = wall + 30000L; straight.nextEndTime = wall + 60000L;
        CrossTli crossing = new CrossTli();
        crossing.lon = 1130000000; crossing.lat = 230000000;
        crossing.dist = 120; crossing.inAngle = 90;
        crossing.phases = new LightPhase[] {left, straight};
        LightInfoResult result = new LightInfoResult();
        result.status = 0; result.lastReqTime = 20261124L;
        result.crossTlis = new CrossTli[] {crossing};
        return BridgePayload.encode(result, 100000L, wall);
    }

    public static String invalid() {
        return BridgePayload.invalid(6, 0L, 101000L, 1790000001000L);
    }

    public static String speedLimitOnly(int limit) {
        CrossTli crossing = new CrossTli();
        crossing.lon = 1130000000; crossing.lat = 230000000;
        crossing.dist = 120; crossing.inAngle = 90;
        crossing.spdLimit = limit;
        crossing.phases = new LightPhase[0];
        LightInfoResult result = new LightInfoResult();
        result.status = 0; result.lastReqTime = 20261129L;
        result.crossTlis = new CrossTli[] {crossing};
        return BridgePayload.encode(result, 100000L, 1790000000000L);
    }
}
