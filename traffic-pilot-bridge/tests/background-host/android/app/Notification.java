package android.app;
import android.content.Context;
public final class Notification {
    public static final String CATEGORY_SERVICE="service";
    public static final int PRIORITY_LOW=-1;
    public String channel,text;
    public static final class Builder {
        private final Notification value=new Notification();
        public Builder(Context context) {}
        public Builder(Context context,String channel) {value.channel=channel;}
        public Builder setSmallIcon(int icon){return this;}
        public Builder setContentTitle(String title){return this;}
        public Builder setContentText(String text){value.text=text;return this;}
        public Builder setContentIntent(PendingIntent intent){return this;}
        public Builder setOngoing(boolean value){return this;}
        public Builder setOnlyAlertOnce(boolean value){return this;}
        public Builder setCategory(String value){return this;}
        public Builder setPriority(int value){return this;}
        public Builder addAction(Action action){return this;}
        public Notification build(){return value;}
    }
    public static final class Action { public static final class Builder {
        public Builder(int icon,String text,PendingIntent intent){}
        public Action build(){return new Action();}
    } }
}
