package dev.korus.kortube;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public final class NativeBridge {

    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("kortube");
            ok = true;
        } catch (UnsatisfiedLinkError ignored) {
            ok = false;
        }
        LOADED = ok;
    }

    private NativeBridge() {}

    public static boolean isNativeLoaded() {
        return LOADED;
    }

    public static native int nativeStartServer(String wsDir, String listenAddr);

    public static native void nativeStopServer(int port);

    public static native String nativeVerifyWal(String wsDir);

    public static native int nativeKorNextPinchMode(int curFs, int curZoom, int scalePct);

    public static native int nativeKorClampPct(int pct);

    public static native int nativeKorIsValidYtCookie(String cookie);

    // Called from native Rust HTTP engine via JNI for TLS/HTTPS fetches using Android's system TLS stack.
    public static byte[] httpGetBytes(String urlStr, String referer) {
        if (urlStr == null || urlStr.isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            if (referer != null && referer.startsWith("__UA_POST_JSON__\n")) {
                String rest = referer.substring("__UA_POST_JSON__\n".length());
                int p1 = rest.indexOf('\n');
                int p2 = p1 >= 0 ? rest.indexOf('\n', p1 + 1) : -1;
                int p3 = p2 >= 0 ? rest.indexOf('\n', p2 + 1) : -1;
                if (p1 >= 0 && p2 > p1 && p3 > p2) {
                    String ua = rest.substring(0, p1);
                    String cookie = rest.substring(p1 + 1, p2);
                    String auth = rest.substring(p2 + 1, p3);
                    String jsonBody = rest.substring(p3 + 1);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Origin", "https://www.youtube.com");
                    if (!cookie.isEmpty()) {
                        conn.setRequestProperty("X-Goog-AuthUser", "0");
                        conn.setRequestProperty("Cookie", cookie);
                    }
                    if (!auth.isEmpty()) conn.setRequestProperty("Authorization", auth);
                    conn.setRequestProperty("User-Agent", ua.isEmpty() ? "Mozilla/5.0" : ua);
                    try (java.io.OutputStream os = conn.getOutputStream()) {
                        os.write(jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            } else if (referer != null && referer.startsWith("__AUTH_POST_JSON2__\n")) {
                String rest = referer.substring("__AUTH_POST_JSON2__\n".length());
                String[] hdrParts = rest.split("\n", 7);
                if (hdrParts.length == 7) {
                    String cookie = hdrParts[0];
                    String auth = hdrParts[1];
                    String clientVer = hdrParts[2];
                    String authUser = hdrParts[3];
                    String pageId = hdrParts[4];
                    String visitor = hdrParts[5];
                    String jsonBody = hdrParts[6];
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Origin", "https://www.youtube.com");
                    conn.setRequestProperty("Referer", "https://www.youtube.com/");
                    conn.setRequestProperty("X-Origin", "https://www.youtube.com");
                    conn.setRequestProperty("X-Youtube-Client-Name", "1");
                    if (!clientVer.isEmpty()) conn.setRequestProperty("X-Youtube-Client-Version", clientVer);
                    conn.setRequestProperty("X-Goog-AuthUser", authUser.isEmpty() ? "0" : authUser);
                    if (!pageId.isEmpty()) conn.setRequestProperty("X-Goog-PageId", pageId);
                    if (!visitor.isEmpty()) conn.setRequestProperty("X-Goog-Visitor-Id", visitor);
                    if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                    if (!auth.isEmpty()) conn.setRequestProperty("Authorization", auth);
                    conn.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
                    try (java.io.OutputStream os = conn.getOutputStream()) {
                        os.write(jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            } else if (referer != null && referer.startsWith("__AUTH_POST_JSON__\n")) {
                String rest = referer.substring("__AUTH_POST_JSON__\n".length());
                int p1 = rest.indexOf('\n');
                int p2 = p1 >= 0 ? rest.indexOf('\n', p1 + 1) : -1;
                if (p1 >= 0 && p2 > p1) {
                    String cookie = rest.substring(0, p1);
                    String auth = rest.substring(p1 + 1, p2);
                    String jsonBody = rest.substring(p2 + 1);
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Origin", "https://www.youtube.com");
                    conn.setRequestProperty("Referer", "https://www.youtube.com/");
                    conn.setRequestProperty("X-Origin", "https://www.youtube.com");
                    conn.setRequestProperty("X-Youtube-Client-Name", "1");
                    conn.setRequestProperty("X-Youtube-Client-Version", "2.20261222.00.00");
                    conn.setRequestProperty("X-Goog-AuthUser", "0");
                    if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                    if (!auth.isEmpty()) conn.setRequestProperty("Authorization", auth);
                    conn.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
                    try (java.io.OutputStream os = conn.getOutputStream()) {
                        os.write(jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            } else if (referer != null && referer.startsWith("__POST_JSON__\n")) {
                String jsonBody = referer.substring("__POST_JSON__\n".length());
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Origin", "https://www.youtube.com");
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } else {
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0");
                if (referer != null && !referer.isEmpty()) {
                    conn.setRequestProperty("Referer", referer);
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                int total = 0;
                while ((n = is.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                    total += n;
                    if (total > 64 * 1024 * 1024) break;
                }
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
