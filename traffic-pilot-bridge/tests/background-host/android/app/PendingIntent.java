package android.app;
import android.content.Context;
import android.content.Intent;
public final class PendingIntent {
    public static final int FLAG_UPDATE_CURRENT=0x08000000,FLAG_IMMUTABLE=0x04000000;
    public static int lastFlags;
    public static Intent lastIntent;
    public static PendingIntent getActivity(Context context,int code,Intent intent,int flags) {
        lastFlags=flags;lastIntent=intent;return new PendingIntent();
    }
}
