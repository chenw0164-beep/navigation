package com.navhud.trafficpilot;

import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Self-instrumenting emulator fixture; exercises the real production writer in three independent processes. */
public final class DownloadProbe extends Instrumentation {
    private static final String DIR = "Download/Navigation/";
    private Bundle arguments;
    private Context app;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args;
        start();
    }

    @Override public void onStart() {
        app = getTargetContext();
        Bundle result = new Bundle();
        try {
            SharedFileExport.initialize(app);
            String phase = arguments.getString("phase");
            if ("start".equals(phase)) startPhase(result);
            else if ("restore".equals(phase)) restorePhase(result);
            else if ("stopped".equals(phase)) stoppedPhase(result);
            else throw new AssertionError("unknown phase");
            result.putString("probe", "PASS");
            finish(-1, result);
        } catch (Throwable e) {
            result.putString("failure", e.toString());
            result.putString("status", SharedFileExport.describe());
            finish(0, result);
        }
    }

    private void startPhase(Bundle result) throws Exception {
        SharedFileExport.startDownload(app);
        waitForWrites();
        check(SharedFileExport.describe().startsWith("共享文件已写入"), "first write");
        List<Uri> rows = owned();
        check(rows.size() == 1, "one published row");
        Uri uri = rows.get(0);
        result.putInt("first_marker_bytes", read(uri).length);
        JSONObject marker = json(uri);
        check(marker.getInt("shared_v") == 1 && marker.isNull("cross") && marker.getLong("source_deadline_wall_ms") == 0,
                "nonempty initial stop marker");
        SharedFileExport.startDownload(app);
        waitForWrites();
        check(owned().equals(rows), "repeated press reused the URI");
        long stamp = System.currentTimeMillis();
        observe(stamp);
        observe(stamp + 1);
        check(json(uri).getInt("sdk_status") == 0 && !json(uri).isNull("cross"), "new source was written");
        SharedFileExport.serviceStopped();
        waitForWrites();
        byte[] stopped = read(uri);
        check(json(uri).isNull("cross"), "immediate invalidate on service end");
        observe(stamp + 2);
        check(Arrays.equals(stopped, read(uri)), "no writes after service end");
        SharedFileExport.serviceStarted(app);
        waitForWrites();
        check(owned().equals(rows) && SharedFileExport.describe().startsWith("共享文件已写入"), "service restart");
        check(app.getSharedPreferences("regression", 0).edit().putLong("id", ContentUris.parseId(uri))
                .putString("last_content", new String(read(uri), "UTF-8")).commit(), "save independent audit");
        result.putInt("stop_marker_bytes", stopped.length);
        result.putString("real_name", SharedFileExport.describe());
    }

    private void restorePhase(Bundle result) throws Exception {
        long id = app.getSharedPreferences("regression", 0).getLong("id", -1L);
        List<Uri> prior = owned();
        check(prior.size() == 1 && id == ContentUris.parseId(prior.get(0)) &&
                new String(read(prior.get(0)), "UTF-8").equals(
                app.getSharedPreferences("regression", 0).getString("last_content", "")),
                "no foreign overwrite between processes");
        result.putString("preexisting_content_unchanged", "true");
        SharedFileExport.serviceStarted(app);
        waitForWrites();
        List<Uri> rows = owned();
        check(rows.size() == 1 && id == ContentUris.parseId(rows.get(0)), "restored original row");
        check(SharedFileExport.describe().startsWith("共享文件已写入") && json(rows.get(0)).isNull("cross"),
                "process restored opt-in with fresh invalid marker");
        long stamp = System.currentTimeMillis();
        observe(stamp);
        observe(stamp + 1);
        check(json(rows.get(0)).getInt("sdk_status") == 0, "restored writer receives fresh data");
        SharedFileExport.stop();
        waitForWrites();
        check(json(rows.get(0)).isNull("cross"), "explicit stop wrote invalid marker");
        byte[] stopped = read(rows.get(0));
        SharedFileExport.serviceStarted(app);
        waitForWrites();
        observe(stamp + 2);
        check(Arrays.equals(stopped, read(rows.get(0))), "manual stop survived service restart");
        result.putLong("reused_id", id);
    }

    private void stoppedPhase(Bundle result) throws Exception {
        List<Uri> rows = owned();
        check(rows.size() == 1, "row count before disabled recovery");
        Uri uri = rows.get(0);
        byte[] before = read(uri);
        SharedFileExport.serviceStarted(app);
        waitForWrites();
        long stamp = System.currentTimeMillis();
        observe(stamp);
        observe(stamp + 1);
        check(Arrays.equals(before, read(uri)), "manual stop survived process restart");
        check(owned().equals(rows), "no additional rows");
        check(app.getContentResolver().delete(uri, null, null) == 1, "remove own fixture only");
        result.putString("manual_stop_persisted", "true");
    }

    private static void observe(long stamp) throws Exception {
        SharedFileExport.observe("{\"speed_limit\":45}", 0, stamp, SystemClock.elapsedRealtime(), System.currentTimeMillis());
        waitForWrites();
    }

    private static void waitForWrites() throws Exception {
        Field worker = SharedFileExport.class.getDeclaredField("IO");
        worker.setAccessible(true);
        ((ExecutorService) worker.get(null)).submit(() -> {}).get(8, TimeUnit.SECONDS);
    }

    private List<Uri> owned() {
        List<Uri> list = new ArrayList<>();
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        try (Cursor c = app.getContentResolver().query(collection, new String[]{"_id"},
                "relative_path=? AND owner_package_name=?", new String[]{DIR, app.getPackageName()}, null)) {
            if (c == null) throw new AssertionError("null cursor");
            while (c.moveToNext()) list.add(ContentUris.withAppendedId(collection, c.getLong(0)));
        }
        return list;
    }

    private JSONObject json(Uri uri) throws Exception { return new JSONObject(new String(read(uri), "UTF-8")); }

    private byte[] read(Uri uri) throws Exception {
        try (InputStream in = app.getContentResolver().openInputStream(uri)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
                check(out.size() <= 4096, "size bound");
            }
            return out.toByteArray();
        }
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
