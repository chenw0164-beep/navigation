package android.os;
public final class PowerManager {
    public boolean exempt;
    public boolean isIgnoringBatteryOptimizations(String pkg) { return exempt; }
    public static final class WakeLock {
        public boolean held=true;
        public boolean isHeld() { return held; }
    }
}
