package android.os;
import java.util.ArrayList;
import java.util.List;
public final class Looper {
    final List<Runnable> pending = new ArrayList<Runnable>();
    boolean quit;
}
