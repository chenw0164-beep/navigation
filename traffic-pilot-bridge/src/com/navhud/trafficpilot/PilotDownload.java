package com.navhud.trafficpilot;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.IOException;
import java.util.regex.Pattern;

/** Access to this app's public downloads in Download/Navigation/. Never replaces another publisher's file. API 29+. */
final class PilotDownload {
    static final String TRAFFIC_NAME = "Navigation-traffic.json";
    static final String ROUTE_NAME = "Navigation-route.json";
    private static final String DIRECTORY = Environment.DIRECTORY_DOWNLOADS + "/Navigation/";
    private static final String[] COLUMNS = {
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
        MediaStore.MediaColumns.IS_PENDING
    };
    final Uri uri;
    final String name;
    final boolean pending;

    private PilotDownload(Uri uri, String name, boolean pending) {
        this.uri = uri;
        this.name = name;
        this.pending = pending;
    }

    private static Uri collection() {
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    private static boolean allowedName(String actual, String targetName) {
        if (targetName.equals(actual)) return true;
        if (actual == null) return false;
        int dot = targetName.lastIndexOf('.');
        String stem = dot > 0 ? targetName.substring(0, dot) : targetName;
        String ext = dot > 0 ? targetName.substring(dot) : "";
        return actual.matches(Pattern.quote(stem) + " \\([0-9]+\\)" + Pattern.quote(ext));
    }

    static PilotDownload findOrCreate(Context app, long rememberedId) throws IOException {
        return findOrCreate(app, rememberedId, TRAFFIC_NAME);
    }

    @SuppressWarnings("deprecation") // setIncludePending is available on API 29 as well.
    static PilotDownload findOrCreate(Context app, long rememberedId, String targetName) throws IOException {
        ContentResolver resolver = app.getContentResolver();
        String owner = app.getPackageName();
        String filter = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.OWNER_PACKAGE_NAME + "=?";
        try (Cursor rows = resolver.query(MediaStore.setIncludePending(collection()), COLUMNS, filter,
                new String[]{DIRECTORY, owner}, MediaStore.MediaColumns._ID + " ASC")) {
            if (rows == null) throw new IOException("Download query unavailable");
            PilotDownload first = null;
            while (rows.moveToNext()) {
                long id = rows.getLong(0);
                boolean pending = rows.getInt(4) != 0;
                if (!DIRECTORY.equals(rows.getString(2)) || !owner.equals(rows.getString(3))) continue;
                if (!allowedName(rows.getString(1), targetName) && !(pending && id == rememberedId)) continue;
                PilotDownload item = new PilotDownload(ContentUris.withAppendedId(collection(), id),
                        rows.getString(1), pending);
                if (id == rememberedId) return item;
                if (first == null) first = item;
            }
            if (first != null) return first;
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, targetName);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, DIRECTORY);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection(), values);
        if (uri == null) throw new IOException("Cannot create download");
        return new PilotDownload(uri, targetName, true);
    }

    long id() { return ContentUris.parseId(uri); }

    String publish(Context app) throws IOException {
        ContentResolver resolver = app.getContentResolver();
        if (pending) {
            ContentValues change = new ContentValues();
            change.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, change, null, null) != 1) throw new IOException("Cannot publish download");
        }
        try (Cursor row = resolver.query(uri, COLUMNS, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(4) != 0 ||
                    !app.getPackageName().equals(row.getString(3)) || !DIRECTORY.equals(row.getString(2))) {
                throw new IOException("Published download unavailable");
            }
            return DIRECTORY + row.getString(1);
        }
    }
}
