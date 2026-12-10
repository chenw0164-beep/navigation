package com.xlsyn.light;
import com.xlsyn.light.bean.LLPoint;
import com.xlsyn.light.bean.LightInfoResult;
/** Compile-only. Never packaged. Descriptor matches the unmodified vendor class. */
public class LightHandler {
    public static LightHandler getInstance() { throw new UnsupportedOperationException(); }
    public synchronized native LightInfoResult nativeGetLightInfo();
    public synchronized native boolean nativeSetRoute(LLPoint[] points, int coordType);
}
