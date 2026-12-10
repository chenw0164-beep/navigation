package com.navhud.trafficpilot;

import android.os.SystemClock;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

/** Optional, authenticated local IPC. A device/container must provide shared loopback. */
public final class LoopbackExport {
    private static final Object LOCK = new Object();
    private static final byte[] EMPTY = new byte[0];
    private static final int PORT = 18765;
    private static final int MAX_BYTES = 4096;
    private static final long MAX_AGE_MS = 5000;
    private static ServerSocket listener;
    private static Socket active;
    private static String token;
    private static long sourceStamp;
    private static long firstObserved;
    private static long lastObserved;
    private static byte[] payload;

    private LoopbackExport() {}

    // Keep source age even while export is disabled. Reopening a socket cannot renew a cached SDK sample.
    public static void observe(String json, int status, long stamp, long now) {
        synchronized (LOCK) {
            if (status != 0 || stamp <= 0 || json == null || json.endsWith("\"cross\":null}")) {
                payload = null;
                return;
            }
            if (stamp < sourceStamp) return;
            if (stamp != sourceStamp) {
                sourceStamp = stamp;
                firstObserved = now;
            }
            byte[] next = json.getBytes(StandardCharsets.UTF_8);
            payload = next.length <= MAX_BYTES ? next : null;
            lastObserved = now;
        }
    }

    public static boolean start() {
        synchronized (LOCK) {
            if (listener != null) return true;
            ServerSocket open = null;
            try {
                open = new ServerSocket();
                open.setReuseAddress(true);
                open.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 2);
                byte[] random = new byte[32];
                new SecureRandom().nextBytes(random);
                StringBuilder encoded = new StringBuilder(64);
                for (byte b : random) encoded.append(String.format(Locale.ROOT, "%02x", b & 255));
                token = encoded.toString();
                listener = open;
                final ServerSocket owned = open;
                Thread worker = new Thread(() -> serve(owned), "NavigationLocalExport");
                worker.setDaemon(true);
                worker.start();
                return true;
            } catch (Exception e) {
                close(open);
                listener = null;
                token = null;
                return false;
            }
        }
    }

    public static String pairCode() {
        synchronized (LOCK) {
            return token == null ? "" : token;
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            close(listener);
            close(active);
            listener = null;
            active = null;
            token = null;
        }
    }

    public static void sdkStopped() {
        synchronized (LOCK) {
            payload = null;
            stop();
        }
    }

    private static void serve(ServerSocket owned) {
        while (!owned.isClosed()) {
            try (Socket socket = owned.accept()) {
                synchronized (LOCK) {
                    if (listener != owned) return;
                    active = socket;
                }
                socket.setSoTimeout(400);
                try {
                    handle(owned, socket);
                } finally {
                    synchronized (LOCK) {
                        if (active == socket) active = null;
                    }
                }
            } catch (IOException ignored) {
                // Invalid or abandoned connections cannot affect the SDK or its broadcast.
            }
        }
    }

    private static void handle(ServerSocket owned, Socket socket) throws IOException {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        long deadline = SystemClock.elapsedRealtime() + 1000;
        int used = 0;
        StringBuilder line = new StringBuilder();
        String request = null;
        String auth = null;
        while (used < 2048 && SystemClock.elapsedRealtime() < deadline) {
            int ch = input.read();
            if (ch < 0) return;
            used++;
            if (ch == '\r') continue;
            if (ch != '\n') {
                if (ch < 32 || ch > 126) return;
                line.append((char) ch);
                continue;
            }
            String next = line.toString();
            line.setLength(0);
            if (request == null) request = next;
            else if (next.isEmpty()) {
                if (!"GET /v1/traffic-pilot HTTP/1.1".equals(request)
                        && !"GET /v1/traffic-pilot HTTP/1.0".equals(request)) {
                    reply(socket, "404 Not Found", EMPTY, -1);
                    return;
                }
                final byte[] data;
                final long age;
                final boolean authorized;
                synchronized (LOCK) {
                    if (owned != listener || token == null) return;
                    authorized = auth != null && MessageDigest.isEqual(
                            ("Bearer " + token).getBytes(StandardCharsets.US_ASCII),
                            auth.getBytes(StandardCharsets.US_ASCII));
                    long now = SystemClock.elapsedRealtime();
                    long firstAge = now - firstObserved;
                    long emissionAge = now - lastObserved;
                    age = firstAge;
                    data = authorized && payload != null && age >= 0 && age < MAX_AGE_MS
                            && emissionAge >= 0 && emissionAge < MAX_AGE_MS ? payload : EMPTY;
                }
                if (!authorized) reply(socket, "401 Unauthorized", EMPTY, -1);
                else if (data.length == 0) reply(socket, "204 No Content", EMPTY, -1);
                else reply(socket, "200 OK", data, age);
                return;
            } else if (next.regionMatches(true, 0, "Authorization:", 0, 14)) {
                if (auth != null) return;
                auth = next.substring(14).trim();
            }
        }
    }

    private static void reply(Socket socket, String status, byte[] body, long age) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nConnection: close\r\nCache-Control: no-store\r\n"
                + "Content-Type: application/json\r\nContent-Length: " + body.length + "\r\n"
                + (age >= 0 ? "X-Traffic-Pilot-Age-Ms: " + age + "\r\n" : "") + "\r\n";
        OutputStream output = socket.getOutputStream();
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    private static void close(java.io.Closeable value) {
        if (value == null) return;
        try { value.close(); } catch (IOException ignored) {}
    }
}

