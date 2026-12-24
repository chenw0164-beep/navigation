import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import com.navhud.trafficpilot.BridgePayload;
import com.navhud.trafficpilot.LocalBridge;
import com.navhud.trafficpilot.RouteSyncPayload;
import com.navhud.trafficpilot.SharedFileLease;
import com.navhud.trafficpilot.SharedFilePayload;
import com.xlsyn.light.LightHandler;
import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class TestBridge {
    private static int assertions;
    private static void check(boolean value, String message) {
        assertions++; if (!value) throw new AssertionError(message);
    }
    private static String last(Context c) { return c.sent.get(c.sent.size() - 1).payload; }
    private static void vector(String name, String payload) {
        System.out.println("VECTOR\t" + name + "\t" + payload);
    }
    private static void sharedReasons() {
        final long wall = 1800000000000L;
        SharedFileLease lease = new SharedFileLease(0, -1, 0);
        String cross = "{\"dist_m\":120,\"in_angle\":90,\"spd_limit_kph\":50,\"phases\":[]}";
        String baseline = lease.invalid(wall, SharedFileLease.Reason.BASELINE);
        check(baseline.contains("\"writer_reason\":\"BASELINE\"") && baseline.contains("\"cross\":null"), "baseline marker");
        lease.observe(cross, 0, 100000L, 1000, wall, true);
        check(lease.record(1000, wall).contains("\"writer_reason\":\"BASELINE\""), "blocked real source");
        lease.observe(null, -1, 0, 1000, wall, true);
        check(lease.record(1000, wall).contains("\"writer_reason\":\"SDK_ERROR\""), "raw SDK failure on blocked stamp");
        lease.observe(null, 0, 100000L, 1000, wall, true);
        check(lease.record(1000, wall).contains("\"writer_reason\":\"NO_USABLE_CROSS\""), "no usable crossing on blocked stamp");
        lease.observe(cross, 0, 0, 1000, wall);
        check(lease.record(1000, wall).contains("\"writer_reason\":\"BAD_SOURCE\""), "missing source stamp");
        lease.observe(cross, 0, 100000L, 1000, wall);
        check(lease.record(1000, wall).contains("\"writer_reason\":\"FRESH\""), "fresh generation");
        // Frozen writer without further observe() still expires strictly at 5000ms.
        check(lease.record(5999, wall + 4999).contains("\"writer_reason\":\"FRESH\""), "frozen writer still fresh at 4999ms");
        check(lease.record(6000, wall + 5000).contains("\"writer_reason\":\"SOURCE_EXPIRED\""), "delayed first publication");
        check(lease.record(800, wall).contains("\"writer_reason\":\"CLOCK_INVALID\""), "elapsed clock regressed");
        // Live 3s lease renewal keeps FRESH across a 30-89s SDK batch without SOURCE_REGRESSED or 5s blackout.
        lease.observe(cross, 0, 100000L, 5100, wall + 4100);
        String renewed = lease.record(6000, wall + 5000);
        check(renewed.contains("\"writer_reason\":\"FRESH\"") && renewed.contains(cross)
                && renewed.contains("\"source_last_req_ms\":100001"), "3s live renewal advances stamp past 5s");
        // Moving car then stopping at a red light must NOT self-poison into SOURCE_REGRESSED.
        String movedCross = "{\"dist_m\":95,\"in_angle\":90,\"spd_limit_kph\":60,\"phases\":[{\"dir\":2,\"cur\":1,\"next\":2,\"cur_end_ms\":"
                + (wall + 120000L) + ",\"next_end_ms\":" + (wall + 150000L) + "}]}";
        String jitteredCross = "{\"dist_m\":95,\"in_angle\":90,\"spd_limit_kph\":60,\"phases\":[{\"dir\":2,\"cur\":1,\"next\":2,\"cur_end_ms\":"
                + (wall + 119999L) + ",\"next_end_ms\":" + (wall + 149999L) + "}]}";
        lease.observe(movedCross, 0, 100000L, 8000, wall + 7000);
        String movedFresh = lease.record(8000, wall + 7000);
        check(movedFresh.contains("\"writer_reason\":\"FRESH\"") && movedFresh.contains("\"source_last_req_ms\":100002"),
                "moved cross advances stamp");
        // Next second stationary with same raw requestStamp and +/-1ms cur_end_ms + minor stamp jitter stays FRESH.
        lease.observe(jitteredCross, 0, 99999L, 9000, wall + 8000);
        String stoppedFresh = lease.record(9000, wall + 8000);
        check(stoppedFresh.contains("\"writer_reason\":\"FRESH\"") && stoppedFresh.contains("\"source_last_req_ms\":100002"),
                "stationary +/-1ms jitter does not self-poison or falsely bump stamp");
        // Gross regression (>60s backwards) with unchanged cross is still rejected as SOURCE_REGRESSED.
        lease.observe(movedCross, 0, 10000L, 10000, wall + 9000);
        check(lease.record(10000, wall + 9000).contains("\"writer_reason\":\"SOURCE_REGRESSED\""), "gross generation regression");
        // Live semantic change still recovers even on a regressed stamp.
        String nextCross = "{\"dist_m\":210,\"in_angle\":180,\"spd_limit_kph\":80,\"phases\":[]}";
        lease.observe(nextCross, 0, 10000L, 11000, wall + 10000);
        String regressedRefresh = lease.record(11000, wall + 10000);
        check(regressedRefresh.contains("\"writer_reason\":\"FRESH\"") && regressedRefresh.contains(nextCross)
                && regressedRefresh.contains("\"source_last_req_ms\":100003"), "live cross update survives regressed stamp");
        // Brief NO_USABLE_CROSS clears immediately and returning to the exact same cross 1s later immediately advances stamp.
        lease.observe(null, 0, 100000L, 12000, wall + 11000);
        check(lease.record(12000, wall + 11000).contains("\"writer_reason\":\"NO_USABLE_CROSS\""), "brief glitch clears immediately");
        lease.observe(nextCross, 0, 100000L, 13000, wall + 12000);
        String recovered = lease.record(13000, wall + 12000);
        check(recovered.contains("\"writer_reason\":\"FRESH\"") && recovered.contains(nextCross)
                && recovered.contains("\"source_last_req_ms\":100004"), "reappearing cross immediately recovers with new stamp");
        // Truly stuck SDK (same semantic cross + +/-1ms jitter for 180s) stays FRESH across a 179s long red light
        // with <=1050ms publish age (even with -50ms tick jitter) and expires cleanly at 180s with SAME_SOURCE_EXPIRED.
        String longRedCross = "{\"dist_m\":95,\"in_angle\":90,\"spd_limit_kph\":60,\"phases\":[{\"dir\":2,\"cur\":1,\"next\":2,\"cur_end_ms\":"
                + (wall + 240000L) + ",\"next_end_ms\":" + (wall + 270000L) + "}]}";
        String longRedJitter = "{\"dist_m\":95,\"in_angle\":90,\"spd_limit_kph\":60,\"phases\":[{\"dir\":2,\"cur\":1,\"next\":2,\"cur_end_ms\":"
                + (wall + 239999L) + ",\"next_end_ms\":" + (wall + 269999L) + "}]}";
        SharedFileLease stuck = new SharedFileLease(0, -1, 0);
        for (int sec = 0; sec <= 180; sec++) {
            long jitter = (sec % 2 == 0) ? -40L : 0L;
            long m = 20000L + sec * 1000L + jitter;
            long w = wall + sec * 1000L + jitter;
            String c = (sec % 2 == 0) ? longRedCross : longRedJitter;
            stuck.observe(c, 0, 200000L, m, w);
            String rec = stuck.record(m + 5, w + 5);
            if (sec < 180) {
                check(rec.contains("\"writer_reason\":\"FRESH\"") && !rec.contains("\"cross\":null"),
                        "live batch stays FRESH at t=" + sec + "s");
                int ageIdx = rec.indexOf("\"source_age_at_publish_ms\":");
                int ageEnd = rec.indexOf(',', ageIdx);
                long ageAtPublish = Long.parseLong(rec.substring(ageIdx + "\"source_age_at_publish_ms\":".length(), ageEnd));
                check(ageAtPublish >= 0L && ageAtPublish <= 1100L,
                        "1900ms renewal keeps publish age <=1100ms (got " + ageAtPublish + " at t=" + sec + "s)");
            } else {
                check(rec.contains("\"writer_reason\":\"SAME_SOURCE_EXPIRED\"") && rec.contains("\"cross\":null")
                        && rec.contains("\"source_age_at_publish_ms\":-1"), "stuck SDK expires at 180s");
            }
        }
        // Without speed limit, once all phase deadlines pass, lease stops renewing and expires within 5s.
        SharedFileLease phaseOnly = new SharedFileLease(0, -1, 0);
        String shortPhase = "{\"dist_m\":40,\"in_angle\":0,\"spd_limit_kph\":-1,\"phases\":[{\"dir\":2,\"cur\":1,\"next\":2,\"cur_end_ms\":"
                + (wall + 4000L) + ",\"next_end_ms\":" + (wall + 8000L) + "}]}";
        phaseOnly.observe(shortPhase, 0, 300000L, 1000, wall);
        phaseOnly.observe(shortPhase, 0, 300000L, 4500, wall + 3500); // live (3500 < 8000), renews at 4500
        check(phaseOnly.record(5000, wall + 4000).contains("\"writer_reason\":\"FRESH\""), "phase-only still live before next_end_ms");
        phaseOnly.observe(shortPhase, 0, 300000L, 9500, wall + 8500); // past next_end_ms (8500 > 8000), must NOT renew
        check(phaseOnly.record(9500, wall + 8500).contains("\"writer_reason\":\"SAME_SOURCE_EXPIRED\"")
                && phaseOnly.record(9500, wall + 8500).contains("\"cross\":null"), "ended phases without limit stop renewing");
        check(lease.invalid(wall).contains("\"writer_reason\":\"STOP\""), "stop marker");
        check(lease.invalid(wall, SharedFileLease.Reason.PERSIST_ERROR).contains("\"writer_reason\":\"PERSIST_ERROR\""), "persist failure");
        // Reboot / Anco container restart sanitization: pre-reboot savedMono > nowMono must re-anchor to 0, never leak huge sent_elapsed_ms.
        SharedFileLease rebooted = SharedFileLease.fromPersisted(500000L, 900000000L, wall - 60000L, 12000L, wall);
        check(rebooted.sourceStamp() == 500000L && rebooted.firstElapsed() == 0L && rebooted.firstWall() == wall - 60000L,
                "pre-reboot savedMono clamped to 0");
        String rebootBaseline = rebooted.invalid(wall, SharedFileLease.Reason.BASELINE);
        check(rebootBaseline.contains("\"sent_elapsed_ms\":0,") && rebootBaseline.contains("\"source_last_req_ms\":500000"),
                "post-reboot BASELINE emits sent_elapsed_ms=0");
        rebooted.observe(cross, 0, 500500L, 12000L, wall);
        String rebootFresh = rebooted.record(12010L, wall + 10L);
        check(rebootFresh.contains("\"writer_reason\":\"FRESH\"") && rebootFresh.contains("\"sent_elapsed_ms\":12000,")
                && rebootFresh.contains(cross), "first post-reboot FRESH stays monotonic (>=0) and valid");
        // Future savedWall or cold savedStamp=0 sanitize cleanly.
        SharedFileLease futureWall = SharedFileLease.fromPersisted(500000L, 5000L, wall + 60000L, 12000L, wall);
        check(futureWall.firstElapsed() == 5000L && futureWall.firstWall() == wall, "future savedWall clamped to nowWall");
        SharedFileLease coldBoot = SharedFileLease.fromPersisted(0L, 900000000L, wall, 12000L, wall);
        check(coldBoot.sourceStamp() == 0L && coldBoot.firstElapsed() == -1L && coldBoot.firstWall() == 0L,
                "cold persisted state stays canonical");
    }
    private static LightInfoResult sample() {
        LightPhase p = new LightPhase(); p.flowDir=2; p.curState=1; p.nextState=2;
        p.curEndTime=1700000023000L; p.nextEndTime=1700000053000L;
        CrossTli a = new CrossTli(); a.lon=1130000000; a.lat=230000000;
        a.dist=80; a.inAngle=90; a.phases=new LightPhase[] {p,p,p,p,p};
        CrossTli b = new CrossTli(); b.lon=123; b.phases=new LightPhase[] {p};
        LightInfoResult r = new LightInfoResult(); r.status=0; r.lastReqTime=123456789;
        r.crossTlis=new CrossTli[] {a,b}; return r;
    }
    public static void main(String[] args) throws Exception {
        sharedReasons();
        LocalBridge.onSdkInit(Boolean.TRUE, null);
        check(HandlerThread.started==0, "no context does not start worker");
        Context c = new Context();
        LocalBridge.onSdkInit(Boolean.FALSE,c);
        check(HandlerThread.started==0, "failed SDK init never starts worker");
        check(last(c).contains("\"cross\":null"), "failed init clears stale data");
        LightHandler.result=sample();
        LocalBridge.onSdkInit(Boolean.TRUE,c);
        check(HandlerThread.started==1, "success starts background worker");
        check(Handler.runOne(), "worker runs without any UI callback");
        check(LightHandler.reads==1, "worker reads original same-process SDK");
        String first=last(c); vector("normal",first);
        check(first.contains("\"source_last_req_ms\":123456789"), "preserve actual request timestamp");
        check(!first.contains("\"lon_e7\":123,"), "only nearest cross");
        check(first.split("cur_end_ms",-1).length-1==4, "four-phase cap");
        check(Handler.lastDelay==1000, "background poll is 1 Hz");
        SystemClock.now=2000;
        check(Handler.runOne(), "repeat poll");
        check(last(c).contains("\"source_last_req_ms\":123456789"), "repeat does not fabricate SDK freshness");
        check(last(c).contains("\"sent_elapsed_ms\":2000"), "separate monotonic sender age");
        vector("unchanged_source_timestamp",last(c));
        boolean sawPrimary = false, sawRoundcast = false;
        for(int i=0;i<c.sent.size();i++) {
            Intent in=c.sent.get(i);
            check(LocalBridge.ACTION.equals(in.action), "explicit action");
            boolean isPrimary = LocalBridge.RECEIVER_PACKAGE.equals(in.packageName);
            boolean isRoundcast = LocalBridge.ROUNDCAST_PACKAGE.equals(in.packageName);
            check(isPrimary || isRoundcast, "explicit receiver package");
            if (isPrimary) sawPrimary = true;
            if (isRoundcast) sawRoundcast = true;
            check(LocalBridge.PERMISSION.equals(c.permissions.get(i)), "signature permission required from receiver");
            check(in.payload.getBytes("UTF-8").length<=BridgePayload.MAX_PAYLOAD_BYTES,"payload cap");
        }
        check(sawPrimary && sawRoundcast, "both explicit receivers receive signature broadcast");
        LightHandler.result.status=10;
        Handler.runOne(); vector("sdk_status_10",last(c));
        check(last(c).contains("\"sdk_status\":10"), "preserve SDK error status");
        check(last(c).contains("\"cross\":null"), "SDK error never forwards valid cross");
        LightHandler.result=null;
        Handler.runOne(); vector("sdk_null",last(c));
        check(last(c).contains("\"sdk_status\":1"), "null result invalid");
        LightHandler.fail=true; Handler.runOne(); vector("sdk_exception",last(c));
        check(last(c).contains("\"cross\":null"),"native exception invalid");
        LightHandler.fail=false;
        LightHandler.result=sample(); LightHandler.result.crossTlis[0].phases=new LightPhase[] {null,null};
        Handler.runOne(); vector("no_phases",last(c));
        check(last(c).contains("\"cross\":null"),"empty phase result clears immediately");
        LightHandler.result=sample(); LightHandler.result.crossTlis[0].phases=new LightPhase[0];
        LightHandler.result.crossTlis[0].spdLimit=60;
        Handler.runOne(); vector("limit_without_phases",last(c));
        check(last(c).contains("\"spd_limit_kph\":60"),"valid road limit survives without lamp coverage");
        check(last(c).contains("\"phases\":[]"),"limit-only data never invents a signal");
        LightHandler.result.crossTlis[0].spdLimit=201;
        Handler.runOne(); vector("invalid_limit_without_phases",last(c));
        check(last(c).contains("\"cross\":null"),"invalid road limit and absent lamp clear immediately");
        LightHandler.result=sample(); LightHandler.result.lastReqTime=0;
        Handler.runOne(); vector("zero_source_timestamp",last(c));
        check(last(c).contains("\"source_last_req_ms\":0"),"zero timestamp remains zero");
        int readsBeforeRestart=LightHandler.reads;
        LocalBridge.onSdkInit(Boolean.TRUE,c); Handler.runOne();
        check(LightHandler.reads==readsBeforeRestart+1,"restart has one active worker");
        LightHandler.entered=new CountDownLatch(1); LightHandler.release=new CountDownLatch(1);
        Thread reader=new Thread(new Runnable(){ public void run(){Handler.runOne();}});
        reader.start(); check(LightHandler.entered.await(2,TimeUnit.SECONDS),"concurrent read entered SDK");
        final CountDownLatch stopped=new CountDownLatch(1);
        Thread stopper=new Thread(new Runnable(){public void run(){LocalBridge.stop();stopped.countDown();}});
        stopper.start();
        check(!stopped.await(50,TimeUnit.MILLISECONDS),"stop drains in-flight SDK read before native destroy can proceed");
        LightHandler.release.countDown(); reader.join(2000); stopper.join(2000);
        check(stopped.getCount()==0,"stop completes after read");
        check(last(c).contains("\"sdk_status\":2"),"destroy sends explicit invalidation");
        vector("destroy",last(c));
        int afterStop=LightHandler.reads;
        check(!Handler.runOne(),"no scheduled job remains after stop");
        check(LightHandler.reads==afterStop,"no native call after lifecycle stop");
        LightHandler.entered=null; LightHandler.release=null;
        c.reject=true; LocalBridge.onSdkInit(Boolean.TRUE,c); Handler.runOne(); LocalBridge.stop();
        check(true,"permission rejection cannot crash SDK owner");
        LightInfoResult worst=sample();
        worst.lastReqTime=Long.MIN_VALUE;
        for(LightPhase p:worst.crossTlis[0].phases){p.curEndTime=Long.MIN_VALUE;p.nextEndTime=Long.MAX_VALUE;p.flowDir=Integer.MIN_VALUE;}
        String bound=BridgePayload.encode(worst,Long.MIN_VALUE,Long.MAX_VALUE);
        check(bound.getBytes("UTF-8").length<BridgePayload.MAX_PAYLOAD_BYTES,"worst numeric payload remains bounded");
        vector("numeric_bounds",bound);
        testV8RouteSyncAndMultiCrossing();
        System.out.println("ASSERTIONS\t"+assertions);
    }

    private static void testV8RouteSyncAndMultiCrossing() {
        long nowWall = System.currentTimeMillis();
        // 1) SharedFilePayload exports primary coords + light_type + user_pref + nxt[] up to 3 upcoming crossings
        LightInfoResult multi = sample();
        multi.crossTlis[0].lon = 1136050000;
        multi.crossTlis[0].lat = 229010000;
        multi.crossTlis[0].lightType = 2;
        multi.crossTlis[0].userPref = 1;
        multi.crossTlis[1].lon = 1136080000;
        multi.crossTlis[1].lat = 229040000;
        multi.crossTlis[1].dist = 320;
        multi.crossTlis[1].inAngle = 90;
        multi.crossTlis[1].lightType = 1;
        multi.crossTlis[1].userPref = 2;
        LightPhase nextP = new LightPhase();
        nextP.flowDir = 2; nextP.curState = 1; nextP.nextState = 2;
        nextP.curEndTime = nowWall + 30000L; nextP.nextEndTime = nowWall + 60000L;
        multi.crossTlis[1].phases = new LightPhase[] { nextP };
        String sharedCross = SharedFilePayload.cross(multi);
        check(sharedCross != null && sharedCross.contains("\"lon_e7\":1136050000") && sharedCross.contains("\"lat_e7\":229010000"),
                "v8 shared cross carries GCJ-02 e7 coordinates");
        check(sharedCross.contains("\"light_type\":2") && sharedCross.contains("\"user_pref\":1"),
                "v8 shared cross carries light_type and user_pref");
        check(sharedCross.contains("\"nxt\":[{\"lon_e7\":1136080000,\"lat_e7\":229040000,\"dist_m\":320"),
                "v8 shared cross carries nxt[] upcoming crossing");
        check(sharedCross.length() <= SharedFilePayload.MAX_CROSS_JSON_CHARS, "v8 shared cross remains bounded");

        // 2) RouteSyncPayload strict validation (valid active, clear, malformed, bounds)
        String routeRev1 = "{\"route_v\":1,\"rev\":1,\"active\":1,\"updated_wall_ms\":" + nowWall
                + ",\"coord\":0,\"pts\":[1136050000,229010000,1136080000,229040000,1136100000,229060000]}";
        RouteSyncPayload p1 = RouteSyncPayload.parse(routeRev1);
        check(p1 != null && p1.active && p1.rev == 1L && p1.coordType == 0 && p1.points.length == 3,
                "valid v1 route sync parses cleanly");
        check(p1.points[0].lon == 1136050000 && p1.points[0].lat == 229010000, "first route point exact");
        check(RouteSyncPayload.parse("{\"route_v\":1,\"rev\":2,\"active\":1,\"updated_wall_ms\":" + nowWall
                + ",\"coord\":0,\"pts\":[1136050000,229010000]}") == null, "single-point route rejected");
        check(RouteSyncPayload.parse("{\"route_v\":1,\"rev\":2,\"active\":1,\"updated_wall_ms\":" + nowWall
                + ",\"coord\":9,\"pts\":[1136050000,229010000,1136080000,229040000]}") == null, "bad coordType rejected");
        RouteSyncPayload cleared = RouteSyncPayload.parse("{\"route_v\":1,\"rev\":2,\"active\":0,\"updated_wall_ms\":"
                + nowWall + ",\"coord\":0,\"pts\":[]}");
        check(cleared != null && !cleared.active && cleared.rev == 2L && cleared.points.length == 0,
                "active=0 clear marker parses cleanly");

        // 3) LocalBridge applies route via nativeSetRoute once per rev, clears on reroute/stop, re-applies on new reroute & SDK restart
        Context ctx = new Context();
        LightHandler.result = multi;
        LightHandler.fail = false;
        LightHandler.routeResult = true;
        LightHandler.routeCalls = 0;
        LightHandler.lastRoutePoints = null;
        LocalBridge.onSdkInit(Boolean.TRUE, ctx);
        LocalBridge.submitRouteSync(p1);
        Handler.runOne();
        check(LightHandler.routeCalls == 1 && LightHandler.lastRouteCoordType == 0 && LightHandler.lastRoutePoints.length == 3,
                "nativeSetRoute invoked once for rev 1");
        check("{\"rev\":1,\"pts\":3,\"ok\":1}".equals(LocalBridge.routeSyncJson()), "route_sync ack reports rev 1");
        // Duplicate tick without rev change must NOT re-call nativeSetRoute
        Handler.runOne();
        check(LightHandler.routeCalls == 1, "same rev not re-sent to nativeSetRoute");
        // Yaw reroute clears old route (active=0) -> no invalid nativeSetRoute call, ack updates to pts=0
        LocalBridge.submitRouteSync(cleared);
        Handler.runOne();
        check(LightHandler.routeCalls == 1, "active=0 clear never calls nativeSetRoute with empty array");
        check("{\"rev\":2,\"pts\":0,\"ok\":1}".equals(LocalBridge.routeSyncJson()), "clear updates route_sync rev 2");
        // Reroute completes with rev 3 -> immediately injects new route via nativeSetRoute!
        RouteSyncPayload p3 = RouteSyncPayload.parse("{\"route_v\":1,\"rev\":3,\"active\":1,\"updated_wall_ms\":" + nowWall
                + ",\"coord\":0,\"pts\":[1136120000,229070000,1136150000,229090000]}");
        LocalBridge.submitRouteSync(p3);
        Handler.runOne();
        check(LightHandler.routeCalls == 2 && LightHandler.lastRoutePoints.length == 2
                && LightHandler.lastRoutePoints[0].lon == 1136120000,
                "post-reroute rev 3 immediately replaces route in nativeSetRoute");
        // SDK restart while route rev 3 is still active automatically re-injects rev 3!
        LocalBridge.stop();
        LocalBridge.onSdkInit(Boolean.TRUE, ctx);
        Handler.runOne();
        check(LightHandler.routeCalls == 3, "SDK restart automatically re-applies active route");
        LocalBridge.stop();

        // 4) SharedFileLease emits shared_v=2 and embeds route_sync telemetry cleanly
        SharedFileLease leaseV2 = new SharedFileLease(0, -1, 0);
        leaseV2.observe(sharedCross, 0, 700000L, 1000L, nowWall);
        String recV2 = leaseV2.record(1000L, nowWall, "{\"rev\":3,\"pts\":2,\"ok\":1}");
        check(recV2.contains("\"shared_v\":2,") && recV2.contains("\"route_sync\":{\"rev\":3,\"pts\":2,\"ok\":1}"),
                "SharedFileLease emits shared_v=2 with route_sync ack");
        check(recV2.length() < SharedFileLease.MAX_BYTES, "shared_v=2 record within 4096B cap");
    }
}
