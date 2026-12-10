package com.xlsyn.light;
import com.xlsyn.light.bean.LLPoint;
import com.xlsyn.light.bean.LightInfoResult;
import java.util.concurrent.CountDownLatch;
public class LightHandler {
    public static final LightHandler INSTANCE = new LightHandler();
    public static LightInfoResult result;
    public static boolean fail;
    public static boolean routeResult = true;
    public static int reads;
    public static int routeCalls;
    public static LLPoint[] lastRoutePoints;
    public static int lastRouteCoordType = -1;
    public static CountDownLatch entered, release;
    public static LightHandler getInstance() { return INSTANCE; }
    public synchronized LightInfoResult nativeGetLightInfo() {
        reads++;
        if (entered != null) entered.countDown();
        if (release != null) {
            try { release.await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
        }
        if (fail) throw new IllegalStateException("host test SDK failure");
        return result;
    }
    public synchronized boolean nativeSetRoute(LLPoint[] points, int coordType) {
        routeCalls++;
        lastRoutePoints = points;
        lastRouteCoordType = coordType;
        return routeResult;
    }
}
