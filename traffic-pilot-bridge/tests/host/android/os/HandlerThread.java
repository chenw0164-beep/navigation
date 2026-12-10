package android.os;
public class HandlerThread {
    public static int started;
    private final Looper looper = new Looper();
    public HandlerThread(String name) {}
    public void start() { started++; }
    public Looper getLooper() { return looper; }
    public boolean quitSafely() { looper.quit = true; return true; }
}
