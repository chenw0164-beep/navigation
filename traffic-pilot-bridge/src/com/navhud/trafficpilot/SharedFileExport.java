package com.navhud.trafficpilot;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Commands, traffic file writes, and companion route file reads run on one IO worker; SDK observation never blocks. */
public final class SharedFileExport {
    private static final String EMPTY_ROUTE_JSON =
            "{\"route_v\":1,\"rev\":0,\"active\":0,\"updated_wall_ms\":0,\"coord\":0,\"pts\":[]}";
    private static final Object LOCK = new Object();
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "NavigationSharedFile");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile Context context;
    private static volatile String description = "尚未选择共享文件";
    private static volatile boolean accepting;
    // Under LOCK: coalesce successive observations, but never across a lifecycle/user command.
    private static Update queued;
    private static long newestStamp;
    private static String newestCross;
    // Worker only.
    private static Uri target;
    private static Uri routeTarget;
    private static boolean managed, needBaseline, statePersisted;
    private static String label = "";
    private static String routeLabel = "";
    private static String lastRouteRaw = "";
    private static long lastRoutePollMono = -1L;
    private static long blockedThrough;
    private static String baselineCross;
    private static SharedPreferences prefs;
    private static SharedFileLease lease;

    private SharedFileExport() {}

    public static void initialize(Context supplied) {
        if (supplied != null) {
            Context app = supplied.getApplicationContext();
            context = app == null ? supplied : app;
        }
    }

    private static void load() {
        if (prefs != null) return;
        prefs = context.getSharedPreferences("navhud_shared_file_lease", Context.MODE_PRIVATE);
        long savedStamp = prefs.getLong("source", 0L);
        long savedMono = prefs.getLong("first_mono", -1L);
        long savedWall = prefs.getLong("first_wall", 0L);
        lease = SharedFileLease.fromPersisted(savedStamp, savedMono, savedWall,
                SystemClock.elapsedRealtime(), System.currentTimeMillis());
        boolean changed = lease.sourceStamp() != savedStamp
                || lease.firstElapsed() != savedMono
                || lease.firstWall() != savedWall;
        statePersisted = !changed || prefs.edit().putLong("source", lease.sourceStamp())
                .putLong("first_mono", lease.firstElapsed()).putLong("first_wall", lease.firstWall()).commit();
    }

    private static void command(Runnable job) {
        synchronized (LOCK) {
            queued = null;
            IO.execute(() -> {
                if (context == null) return;
                try { load(); job.run(); }
                catch (RuntimeException error) {
                    description = "共享文件操作失败（" + error.getClass().getSimpleName() + "），可重新开始";
                }
            });
        }
    }

    public static void observe(String cross, int status, long stamp, long mono, long wall) {
        synchronized (LOCK) {
            if (status == 0 && cross != null) {
                if (stamp > newestStamp && stamp <= 9007199254740991L) newestStamp = stamp;
                newestCross = cross;
            } else {
                newestCross = null;
            }
            if (!accepting) return;
            Update update = queued;
            if (update == null) {
                update = new Update();
                queued = update;
                IO.execute(update);
            }
            update.cross = cross;
            update.status = status;
            update.stamp = stamp;
            update.mono = mono;
            update.wall = wall;
        }
    }

    private static final class Update implements Runnable {
        String cross;
        int status;
        long stamp, mono, wall;
        @Override public void run() {
            synchronized (LOCK) { if (queued == this) queued = null; }
            if (target == null) return;
            try {
                pollRouteFile(SystemClock.elapsedRealtime());
                if (needBaseline && stamp > 0L) {
                    blockedThrough = Math.max(blockedThrough, stamp);
                    baselineCross = cross;
                    needBaseline = false;
                }
                long before = lease.sourceStamp();
                long beforeMono = lease.firstElapsed();
                long beforeWall = lease.firstWall();
                boolean sameBaselineCross = baselineCross == null ? cross == null : baselineCross.equals(cross);
                boolean blocked = stamp <= blockedThrough && sameBaselineCross;
                lease.observe(cross, status, stamp, mono, wall, blocked);
                if (!blocked && status == 0 && cross != null) {
                    blockedThrough = 0L;
                    baselineCross = null;
                }
                if (lease.sourceStamp() != before || lease.firstElapsed() != beforeMono
                        || lease.firstWall() != beforeWall) statePersisted = false;
                if (!statePersisted) {
                    statePersisted = prefs.edit().putLong("source", lease.sourceStamp())
                            .putLong("first_mono", lease.firstElapsed()).putLong("first_wall", lease.firstWall()).commit();
                }
                long now = System.currentTimeMillis();
                String routeSyncJson = LocalBridge.routeSyncJson();
                String record = statePersisted
                        ? lease.record(SystemClock.elapsedRealtime(), now, routeSyncJson)
                        : lease.invalid(now, SharedFileLease.Reason.PERSIST_ERROR, routeSyncJson);
                write(target, managed, record);
                description = buildActiveDescription();
            } catch (IOException | RuntimeException e) { failed(e); }
        }
    }

    private static String buildActiveDescription() {
        StringBuilder sb = new StringBuilder(160).append("共享文件已写入：").append(label);
        if (routeTarget != null) {
            sb.append("\n路线同步文件：").append(routeLabel)
              .append("（").append(LocalBridge.describeRouteSync()).append("）");
        }
        return sb.toString();
    }

    private static void pollRouteFile(long nowMono) {
        if (routeTarget == null) return;
        if (lastRoutePollMono >= 0L && nowMono >= lastRoutePollMono && (nowMono - lastRoutePollMono) < 850L) {
            return;
        }
        lastRoutePollMono = nowMono;
        try {
            String raw = readBounded(routeTarget, RouteSyncPayload.MAX_BYTES);
            if (raw == null || raw.isEmpty() || raw.equals(lastRouteRaw)) return;
            RouteSyncPayload parsed = RouteSyncPayload.parse(raw);
            if (parsed != null) {
                lastRouteRaw = raw;
                LocalBridge.submitRouteSync(parsed);
            }
        } catch (IOException | RuntimeException ignored) {
            // Torn write or transient SAF error: retry on the next 1s tick without disturbing traffic output.
        }
    }

    private static void baseline() {
        lease.invalidate();
        synchronized (LOCK) {
            blockedThrough = newestStamp;
            baselineCross = newestCross;
            needBaseline = newestStamp <= 0L;
        }
    }

    private static void failed(Exception error) {
        description = "共享文件写入失败：" + label + "（" + error.getClass().getSimpleName() + "），可重新开始";
    }

    private static void option(boolean enabled) throws IOException {
        if (prefs.getBoolean("download_enabled", false) == enabled) return;
        if (!prefs.edit().putBoolean("download_enabled", enabled).commit()) throw new IOException("无法保存输出开关");
    }

    public static void start(Context supplied, final Uri selected) {
        if (selected == null) return;
        initialize(supplied);
        command(() -> configure(selected));
    }

    public static void startRoute(Context supplied, final Uri selected) {
        if (selected == null) return;
        initialize(supplied);
        command(() -> {
            routeTarget = selected;
            routeLabel = documentName(selected);
            lastRouteRaw = "";
            lastRoutePollMono = -1L;
            pollRouteFile(SystemClock.elapsedRealtime());
            if (target != null) description = buildActiveDescription();
        });
    }

    public static void startDownload(Context supplied) {
        initialize(supplied);
        command(() -> configure(null));
    }

    private static void configureRouteDownload() {
        try {
            PilotDownload item = PilotDownload.findOrCreate(context,
                    prefs.getLong("route_download_id", -1L), PilotDownload.ROUTE_NAME);
            if (prefs.getLong("route_download_id", -1L) != item.id()) {
                prefs.edit().putLong("route_download_id", item.id()).commit();
            }
            if (item.pending) {
                write(item.uri, true, EMPTY_ROUTE_JSON);
            } else {
                String existing = readBounded(item.uri, RouteSyncPayload.MAX_BYTES);
                if (existing == null || existing.trim().isEmpty()) {
                    write(item.uri, true, EMPTY_ROUTE_JSON);
                }
            }
            routeLabel = item.publish(context);
            routeTarget = item.uri;
            lastRouteRaw = "";
            lastRoutePollMono = -1L;
            pollRouteFile(SystemClock.elapsedRealtime());
        } catch (IOException | RuntimeException ignored) {
            // Route sync is additive; never fail primary traffic light export if route file setup fails.
            routeTarget = null;
            routeLabel = "";
        }
    }

    private static void configure(Uri selected) {
        if (selected == null && Build.VERSION.SDK_INT < 29) {
            description = "写入下载目录需要 Android 10 或更高版本，可选择共享文件";
            return;
        }
        accepting = false;
        // Invalidate the previous destination before switching modes. Keep the same managed row on retry.
        if (target != null && !(managed && selected == null) && !target.equals(selected)) invalidateTarget();
        target = null;
        managed = selected == null;
        label = managed ? "Download/Navigation/Navigation-traffic.json" : "所选文档";
        try {
            baseline();
            Uri uri = selected;
            PilotDownload item = null;
            if (managed) {
                item = PilotDownload.findOrCreate(context, prefs.getLong("download_id", -1L), PilotDownload.TRAFFIC_NAME);
                if (prefs.getLong("download_id", -1L) != item.id() &&
                        !prefs.edit().putLong("download_id", item.id()).commit()) throw new IOException("无法记录下载文件");
            } else {
                option(false);
                label = documentName(selected);
            }
            if (item != null) uri = item.uri;
            String marker = lease.invalid(System.currentTimeMillis(), SharedFileLease.Reason.BASELINE,
                    LocalBridge.routeSyncJson());
            write(uri, managed, marker);
            verify(uri, marker);
            if (item != null) {
                label = item.publish(context);
                option(true);
                configureRouteDownload();
            }
            target = uri;
            accepting = true;
            description = buildActiveDescription();
        } catch (IOException | RuntimeException error) { failed(error); }
    }

    private static String documentName(Uri uri) {
        try (Cursor c = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) { /* A write-capable SAF provider may omit display metadata. */ }
        return "所选文档";
    }

    private static void invalidateTarget() {
        baseline();
        if (target != null) {
            try { write(target, managed, lease.invalid(System.currentTimeMillis(),
                    SharedFileLease.Reason.STOP, LocalBridge.routeSyncJson())); }
            catch (IOException | RuntimeException error) { failed(error); }
        }
    }

    /** User Stop also revokes our opt-in for a future vendor service restart. */
    public static void stop() {
        command(() -> {
            accepting = false;
            try {
                option(false);
                description = "已停止共享文件输出";
                invalidateTarget();
            } catch (IOException error) { failed(error); }
            finally {
                target = null;
                routeTarget = null;
                lastRouteRaw = "";
            }
        });
    }

    /** Only a real vendor service start may resume the user's opt-in. Never start the service ourselves. */
    public static void serviceStarted(Context supplied) {
        initialize(supplied);
        command(() -> {
            if (target == null && prefs.getBoolean("download_enabled", false)) configure(null);
        });
    }

    public static void serviceStopped() {
        command(() -> {
            accepting = false;
            if (target == null) return;
            description = managed ? "服务已停止，下载文件将在服务启动后恢复：" + label : "已停止共享文件输出";
            invalidateTarget();
            target = null;
            routeTarget = null;
            lastRouteRaw = "";
        });
    }

    public static void sdkStopped() {
        command(() -> {
            if (target != null) {
                description = "服务灯态已失效：" + label;
                invalidateTarget();
            }
        });
    }

    public static String describe() { return description; }

    private static String readBounded(Uri uri, int maxBytes) throws IOException {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[2048];
            int total = 0;
            int n;
            while ((n = input.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void write(Uri uri, boolean download, String record) throws IOException {
        byte[] bytes = record.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > SharedFileLease.MAX_BYTES) throw new IOException("记录长度无效");
        ParcelFileDescriptor descriptor;
        try {
            descriptor = context.getContentResolver().openFileDescriptor(uri, download ? "rw" : "rwt");
        } catch (FileNotFoundException | IllegalArgumentException | UnsupportedOperationException | SecurityException e) {
            if (download) throw e;
            descriptor = context.getContentResolver().openFileDescriptor(uri, "wt");
        }
        if (descriptor == null) throw new IOException("无法打开文件");
        try (FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            if (download) out.getChannel().position(0);
            out.write(bytes);
            if (download) out.getChannel().truncate(bytes.length);
            out.flush();
        }
    }

    /** On first activation require a complete nonempty marker before reporting success or publishing a new row. */
    private static void verify(Uri uri, String record) throws IOException {
        byte[] expected = record.getBytes(StandardCharsets.UTF_8);
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("无法回读文件");
            byte[] got = new byte[expected.length];
            int position = 0;
            while (position < got.length) {
                int count = input.read(got, position, got.length - position);
                if (count <= 0) throw new IOException("回读数据不完整");
                position += count;
            }
            if (input.read() != -1 || !java.util.Arrays.equals(got, expected)) throw new IOException("回读校验失败");
        }
    }
}
