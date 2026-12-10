import android.os.SystemClock;
import com.navhud.trafficpilot.LoopbackExport;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class TestPilotLoopback {
    private static int checks;
    private static void check(boolean expected) {
        if (!expected) throw new AssertionError("loopback check " + (checks + 1));
        checks++;
    }

    private static String ask(String path, String token) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", 18765)) {
            socket.setSoTimeout(2500);
            String request = "GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + (token.isEmpty() ? "" : "Authorization: Bearer " + token + "\r\n") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            InputStream input = socket.getInputStream();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[512];
            int size;
            while ((size = input.read(buffer)) >= 0) data.write(buffer, 0, size);
            return new String(data.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static void main(String[] args) throws Exception {
        SystemClock.now = 1000;
        final String payload = "{\"sdk_status\":0,\"cross\":{\"phases\":[]}}";
        try {
            check(LoopbackExport.start());
            String token = LoopbackExport.pairCode();
            check(token.matches("[a-f0-9]{64}"));
            check(ask("/v1/traffic-pilot", "").startsWith("HTTP/1.1 401"));
            check(ask("/different", token).startsWith("HTTP/1.1 404"));
            check(ask("/v1/traffic-pilot", token).startsWith("HTTP/1.1 204"));
            LoopbackExport.observe(payload, 10, 5, 1000);
            check(ask("/v1/traffic-pilot", token).startsWith("HTTP/1.1 204"));
            LoopbackExport.observe(payload, 0, 5, 1000);
            SystemClock.now = 1500;
            String response = ask("/v1/traffic-pilot", token);
            check(response.startsWith("HTTP/1.1 200"));
            check(response.endsWith(payload));
            check(response.contains("X-Traffic-Pilot-Age-Ms: 500"));
            SystemClock.now = 5999;
            LoopbackExport.observe(payload, 0, 5, 5999);
            check(ask("/v1/traffic-pilot", token).contains("X-Traffic-Pilot-Age-Ms: 4999"));
            SystemClock.now = 6000;
            check(ask("/v1/traffic-pilot", token).startsWith("HTTP/1.1 204"));
            LoopbackExport.stop();
            check(LoopbackExport.start());
            String token2 = LoopbackExport.pairCode();
            check(!token.equals(token2));
            check(ask("/v1/traffic-pilot", token).startsWith("HTTP/1.1 401"));
            LoopbackExport.observe(payload, 0, 5, 6000);
            check(ask("/v1/traffic-pilot", token2).startsWith("HTTP/1.1 204"));
            LoopbackExport.observe(payload, 0, 6, 6000);
            check(ask("/v1/traffic-pilot", token2).startsWith("HTTP/1.1 200"));
            LoopbackExport.sdkStopped();
            check(LoopbackExport.pairCode().isEmpty());
        } finally {
            LoopbackExport.stop();
        }
        System.out.println(checks);
    }
}

