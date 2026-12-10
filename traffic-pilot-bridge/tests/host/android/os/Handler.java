package android.os;
import java.util.ArrayList;
import java.util.List;
public class Handler {
    private static final List<Looper> loops = new ArrayList<Looper>();
    public static long lastDelay;
    private final Looper looper;
    public Handler(Looper value) { looper = value; loops.add(value); }
    public boolean post(Runnable r) { looper.pending.add(r); return true; }
    public boolean postDelayed(Runnable r, long delay) {
        lastDelay = delay; looper.pending.add(r); return true;
    }
    public void removeCallbacksAndMessages(Object token) { looper.pending.clear(); }
    public static boolean runOne() {
        for (Looper value : loops) {
            if (!value.quit && !value.pending.isEmpty()) {
                Runnable next = value.pending.remove(0); next.run(); return true;
            }
        }
        return false;
    }
}
