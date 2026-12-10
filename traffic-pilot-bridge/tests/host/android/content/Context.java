package android.content;
import java.util.ArrayList;
import java.util.List;
public class Context {
    public final List<Intent> sent = new ArrayList<Intent>();
    public final List<String> permissions = new ArrayList<String>();
    public boolean reject;
    public Context getApplicationContext() { return this; }
    public void sendBroadcast(Intent intent, String permission) {
        if (reject) throw new SecurityException("host test permission mismatch");
        sent.add(intent);
        permissions.add(permission);
    }
}
