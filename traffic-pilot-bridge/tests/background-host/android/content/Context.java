package android.content;
import android.app.NotificationManager;
import android.os.PowerManager;
public class Context {
    public static final String POWER_SERVICE="power",NOTIFICATION_SERVICE="notification";
    public final PowerManager power=new PowerManager();
    public final NotificationManager manager=new NotificationManager();
    public boolean fine,background;
    public Object getSystemService(String name) { return POWER_SERVICE.equals(name)?power:manager; }
    public String getPackageName() { return "com.mojoxing.light"; }
    public int checkSelfPermission(String name) { return ("fine".equals(name)?fine:background)?0:-1; }
}
