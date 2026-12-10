import android.app.PendingIntent;
import android.app.Service;
import android.os.Build;
import android.os.PowerManager;
import com.navhud.trafficpilot.BackgroundSupport;
import com.navhud.trafficpilot.BackgroundSettingsActivity;
import com.navhud.trafficpilot.SharedFileExport;

public final class TestBackground {
    private static int assertions;
    private static void check(boolean condition,String message){assertions++;if(!condition)throw new AssertionError(message);}
    public static void main(String[] args){
        Service service=new Service();
        PowerManager.WakeLock existingLock=new PowerManager.WakeLock();
        check(!BackgroundSupport.isServiceRunning(),"no service yet");
        BackgroundSupport.refreshNotification(service);
        check(service.manager.count==0,"no notification before existing foreground service");
        BackgroundSupport.onWakeLockAcquired(service,existingLock);
        check(!BackgroundSupport.isPartialWakeLockHeld(),"lock not represented as active without successful service start");
        BackgroundSupport.onServiceStarted(service);
        check(SharedFileExport.starts==1,"resume saved download only on a vendor service start");
        check(BackgroundSupport.isServiceRunning(),"successful lifecycle marks running");
        check(BackgroundSupport.isPartialWakeLockHeld(),"reports real existing lock");
        check(service.manager.count==1 && service.manager.lastId==1001,"reuse original foreground notification id");
        check("keep_alive_channel".equals(service.manager.last.channel),"reuse original channel");
        check((PendingIntent.lastFlags & PendingIntent.FLAG_IMMUTABLE)!=0,"Android31+ pending intent immutable");
        check(PendingIntent.lastIntent.target==BackgroundSettingsActivity.class,"explicit settings component");
        check(!BackgroundSupport.batteryExempt(service),"initial exemption false");
        check(!BackgroundSupport.fineLocationGranted(service),"precise permission reflects denial");
        check(!BackgroundSupport.backgroundLocationGranted(service),"background permission reflects denial");
        service.power.exempt=true;service.fine=true;service.background=true;
        BackgroundSupport.refreshNotification(service);
        check(BackgroundSupport.batteryExempt(service),"read updated exemption");
        check(BackgroundSupport.fineLocationGranted(service),"read updated fine permission");
        check(BackgroundSupport.backgroundLocationGranted(service),"read updated background permission");
        check(service.manager.last.text.contains("已允许"),"notification reads actual exemption");
        existingLock.held=false;
        check(!BackgroundSupport.isPartialWakeLockHeld(),"reports lost wake lock honestly");
        existingLock.held=true;
        BackgroundSupport.onServiceDestroyed(new Service());
        check(SharedFileExport.suspends==0,"ignore a stale service destruction");
        check(BackgroundSupport.isServiceRunning(),"different old service cannot stop current owner");
        BackgroundSupport.onServiceDestroyed(service);
        check(SharedFileExport.suspends==1,"suspend file output while retaining the user's option");
        check(!BackgroundSupport.isServiceRunning()&&!BackgroundSupport.isPartialWakeLockHeld(),"destroy clears observation");
        check(existingLock.held,"lock release remains owned by original service lifecycle");
        int before=service.manager.count;BackgroundSupport.refreshNotification(service);
        check(service.manager.count==before,"stopped service never creates new permanent notification");
        Build.VERSION.SDK_INT=21;
        BackgroundSupport.onServiceStarted(service);
        check((PendingIntent.lastFlags & PendingIntent.FLAG_IMMUTABLE)==0,"legacy API avoids unsupported immutable bit");
        check(BackgroundSupport.batteryExempt(service),"preDoze platform treated unrestricted");
        BackgroundSupport.onServiceDestroyed(service);
        System.out.println("ASSERTIONS\t"+assertions);
    }
}
