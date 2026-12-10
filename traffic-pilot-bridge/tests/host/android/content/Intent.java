package android.content;
public class Intent {
    public static final int FLAG_RECEIVER_FOREGROUND = 0x10000000;
    public final String action;
    public String packageName, payload;
    public int flags;
    public Intent(String action) { this.action = action; }
    public Intent setPackage(String name) { packageName = name; return this; }
    public Intent putExtra(String key, String value) {
        if (!"payload".equals(key)) throw new AssertionError("Unexpected extra: " + key);
        payload = value; return this;
    }
    public Intent addFlags(int value) { flags |= value; return this; }
}
