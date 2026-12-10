package android.app;
public final class NotificationManager {
    public int count,lastId;
    public Notification last;
    public void notify(int id,Notification notification){count++;lastId=id;last=notification;}
}
