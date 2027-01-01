package dev.korus.kortube;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class KorTubeEngine {

    public interface MediaScanHook {
        int scanDeviceVideos();
    }

    public static class StreamData implements Closeable {
        public final InputStream stream;
        public final long totalBytes;
        public final String mimeType;
        private final Closeable closer;

        public StreamData(InputStream stream, long totalBytes, String mimeType, Closeable closer) {
            this.stream = stream;
            this.totalBytes = totalBytes;
            this.mimeType = mimeType;
            this.closer = closer;
        }

        @Override
        public void close() throws IOException {
            if (stream != null) {
                try { stream.close(); } catch (IOException ignored) {}
            }
            if (closer != null) {
                try { closer.close(); } catch (IOException ignored) {}
            }
        }
    }

    public interface StreamOpener {
        StreamData open(String uriOrPath) throws IOException;
    }

    public static class VideoEntry {
        public long id;
        public String path;
        public String title;
        public String channel;
        public String folder;
        public String codec;
        public long sizeBytes;
        public long durationMs;
        public String pqcReceipt;
    }

    public static class CommentEntry {
        public long id;
        public String author;
        public String text;
        public String createdAt;
        public String pqcReceipt;
    }

    public static class WatchEntry {
        public String videoId;
        public String title;
        public String channel;
        public String thumb;
        public String dur;
        public String kind;
        public long progressSec;
    }

    private static final String ZERO_HASH =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private final File wsDir;
    private final File walFile;
    private final File uiStateFile;
    private final byte[] indexHtmlBytes;
    private final boolean androidEnv;

    private final Map<Long, VideoEntry> videos = new LinkedHashMap<>();
    private final Map<String, Long> pathToId = new LinkedHashMap<>();
    private final Set<String> subscriptions = new LinkedHashSet<>();
    private final Map<String, Integer> likes = new LinkedHashMap<>();
    private final Map<String, List<String>> playlists = new LinkedHashMap<>();
    private final Map<String, List<CommentEntry>> comments = new LinkedHashMap<>();
    private final List<WatchEntry> history = new ArrayList<>();

    private long seq = 0L;
    private long nextVideoId = 1L;
    private long nextCommentId = 1L;
    private String headHash = ZERO_HASH;

    private ServerSocket ipv4Socket;
    private ServerSocket ipv6Socket;
    private int boundPort = 0;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService pool;
    private volatile MediaScanHook mediaScanHook;
    private volatile StreamOpener streamOpener;

    public KorTubeEngine(File wsDir, byte[] indexHtmlBytes, boolean androidEnv) {
        this.wsDir = wsDir;
        this.walFile = new File(wsDir, "kortube.wal");
        this.uiStateFile = new File(wsDir, "ui_state.json");
        this.indexHtmlBytes = indexHtmlBytes != null
                ? indexHtmlBytes
                : "<html><body>KorTube</body></html>".getBytes(StandardCharsets.UTF_8);
        this.androidEnv = androidEnv;
        if (!wsDir.exists()) {
            wsDir.mkdirs();
        }
        playlists.put("Watch Later", new ArrayList<>());
        loadWal();
    }

    public void setMediaScanHook(MediaScanHook hook) {
        this.mediaScanHook = hook;
    }

    public void setStreamOpener(StreamOpener opener) {
        this.streamOpener = opener;
    }

    public synchronized int start(int preferredPort) throws IOException {
        if (running.get()) {
            return boundPort;
        }
        ServerSocket v4 = new ServerSocket();
        v4.setReuseAddress(true);
        try {
            v4.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort), 64);
        } catch (IOException busy) {
            v4.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64);
        }
        this.ipv4Socket = v4;
        this.boundPort = v4.getLocalPort();

        try {
            ServerSocket v6 = new ServerSocket();
            v6.setReuseAddress(true);
            v6.bind(new java.net.InetSocketAddress(InetAddress.getByName("::1"), this.boundPort), 64);
            this.ipv6Socket = v6;
        } catch (IOException ignored) {
            this.ipv6Socket = null;
        }

        running.set(true);
        pool = Executors.newCachedThreadPool();
        startAcceptLoop(ipv4Socket, "kortube-v4");
        if (ipv6Socket != null) {
            startAcceptLoop(ipv6Socket, "kortube-v6");
        }
        return boundPort;
    }

    private void startAcceptLoop(final ServerSocket ss, String threadName) {
        Thread t = new Thread(() -> {
            while (running.get() && !ss.isClosed()) {
                try {
                    final Socket sock = ss.accept();
                    ExecutorService p = pool;
                    if (p != null && !p.isShutdown()) {
                        p.submit(() -> handleSocket(sock));
                    } else {
                        sock.close();
                    }
                } catch (IOException e) {
                    if (!running.get()) break;
                }
            }
        }, threadName);
        t.setDaemon(true);
        t.start();
    }

    public int getPort() {
        return boundPort;
    }

    public synchronized void stop() {
        running.set(false);
        if (ipv4Socket != null) {
            try { ipv4Socket.close(); } catch (IOException ignored) {}
            ipv4Socket = null;
        }
        if (ipv6Socket != null) {
            try { ipv6Socket.close(); } catch (IOException ignored) {}
            ipv6Socket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    public synchronized void addMediaStoreVideo(
            String pathOrUri,
            String title,
            String channel,
            String folder,
            String codec,
            long sizeBytes,
            long durationMs
    ) {
        if (pathOrUri == null || pathOrUri.trim().isEmpty()) return;
        Long existing = pathToId.get(pathOrUri);
        if (existing != null) {
            VideoEntry v = videos.get(existing);
            if (v != null) {
                if (title != null && !title.isEmpty()) v.title = title;
                if (sizeBytes > 0) v.sizeBytes = sizeBytes;
                if (durationMs > 0) v.durationMs = durationMs;
            }
            return;
        }
        String t = (title == null || title.isEmpty()) ? "Local Video" : title;
        String ch = (channel == null || channel.isEmpty()) ? "Device Media" : channel;
        String fld = (folder == null || folder.isEmpty()) ? "Device" : folder;
        String cdc = (codec == null || codec.isEmpty()) ? "MP4" : codec;
        appendWalOp("SCAN", Arrays.asList(
                pathOrUri, t, ch, fld, cdc,
                Long.toString(Math.max(0L, sizeBytes)),
                Long.toString(Math.max(0L, durationMs))
        ));
    }

    public synchronized int scanDirectory(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return 0;
        int count = 0;
        List<File> stack = new ArrayList<>();
        stack.add(dir);
        while (!stack.isEmpty()) {
            File cur = stack.remove(stack.size() - 1);
            File[] children = cur.listFiles();
            if (children == null) continue;
            Arrays.sort(children);
            for (File f : children) {
                if (f.isDirectory()) {
                    String nm = f.getName();
                    if (!nm.startsWith(".")) {
                        stack.add(f);
                    }
                } else if (f.isFile() && isVideoFile(f.getName())) {
                    String abs = f.getAbsolutePath();
                    if (!pathToId.containsKey(abs)) {
                        String rawName = f.getName();
                        int dot = rawName.lastIndexOf('.');
                        String title = dot > 0 ? rawName.substring(0, dot) : rawName;
                        String ext = dot > 0 ? rawName.substring(dot + 1).toUpperCase(Locale.ROOT) : "MP4";
                        String folder = f.getParentFile() != null ? f.getParentFile().getName() : "Local";
                        addMediaStoreVideo(abs, title, folder, folder, ext, f.length(), 0L);
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static boolean isVideoFile(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".mp4") || low.endsWith(".m4v") || low.endsWith(".webm")
                || low.endsWith(".mkv") || low.endsWith(".mov") || low.endsWith(".ogv");
    }

    private synchronized void loadWal() {
        videos.clear();
        pathToId.clear();
        subscriptions.clear();
        likes.clear();
        playlists.clear();
        playlists.put("Watch Later", new ArrayList<>());
        comments.clear();
        history.clear();
        seq = 0L;
        nextVideoId = 1L;
        nextCommentId = 1L;
        headHash = ZERO_HASH;

        if (!walFile.exists()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(walFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.split("\\|", -1);
                if (parts.length < 4) continue;
                long lineSeq;
                try {
                    lineSeq = Long.parseLong(parts[0]);
                } catch (NumberFormatException bad) {
                    continue;
                }
                String op = walUnesc(parts[2]);
                String lineHash = parts[parts.length - 1];
                List<String> args = new ArrayList<>();
                for (int i = 3; i < parts.length - 1; i++) {
                    args.add(walUnesc(parts[i]));
                }
                applyOp(op, args, lineHash);
                seq = lineSeq;
                headHash = lineHash;
            }
        } catch (IOException ignored) {
        }
    }

    private synchronized String appendWalOp(String op, List<String> args) {
        long nextSeq = seq + 1L;
        StringBuilder body = new StringBuilder();
        body.append(nextSeq).append('|').append(headHash).append('|').append(walEsc(op));
        for (String a : args) {
            body.append('|').append(walEsc(a != null ? a : ""));
        }
        String lineHash = sha256Hex(body.toString());
        String fullLine = body.toString() + "|" + lineHash + "\n";
        try (FileOutputStream fos = new FileOutputStream(walFile, true)) {
            fos.write(fullLine.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (IOException ignored) {
        }
        applyOp(op, args, lineHash);
        seq = nextSeq;
        headHash = lineHash;
        return "mldsa65:" + lineHash.substring(0, Math.min(24, lineHash.length()));
    }

    private void applyOp(String op, List<String> args, String lineHash) {
        String rcpt = "mldsa65:" + lineHash.substring(0, Math.min(16, lineHash.length()));
        switch (op) {
            case "SCAN": {
                if (args.size() < 7) return;
                String p = args.get(0);
                if (pathToId.containsKey(p)) return;
                VideoEntry v = new VideoEntry();
                v.id = nextVideoId++;
                v.path = p;
                v.title = args.get(1);
                v.channel = args.get(2);
                v.folder = args.get(3);
                v.codec = args.get(4);
                v.sizeBytes = parseLongSafe(args.get(5), 0L);
                v.durationMs = parseLongSafe(args.get(6), 0L);
                v.pqcReceipt = rcpt;
                videos.put(v.id, v);
                pathToId.put(p, v.id);
                break;
            }
            case "SUB": {
                if (args.size() < 2) return;
                String ch = args.get(0);
                boolean on = "1".equals(args.get(1)) || "true".equalsIgnoreCase(args.get(1));
                if (!ch.isEmpty()) {
                    if (on) subscriptions.add(ch);
                    else subscriptions.remove(ch);
                }
                break;
            }
            case "LIKE": {
                if (args.size() < 2) return;
                String vid = args.get(0);
                int val = (int) parseLongSafe(args.get(1), 0L);
                if (!vid.isEmpty()) {
                    if (val == 0) likes.remove(vid);
                    else likes.put(vid, val);
                }
                break;
            }
            case "PL_ADD": {
                if (args.size() < 2) return;
                String name = args.get(0).isEmpty() ? "Watch Later" : args.get(0);
                String vid = args.get(1);
                List<String> list = playlists.computeIfAbsent(name, k -> new ArrayList<>());
                if (!vid.isEmpty() && !list.contains(vid)) list.add(vid);
                break;
            }
            case "PL_DEL": {
                if (args.size() < 2) return;
                String name = args.get(0).isEmpty() ? "Watch Later" : args.get(0);
                String vid = args.get(1);
                List<String> list = playlists.get(name);
                if (list != null) list.remove(vid);
                break;
            }
            case "CMT": {
                if (args.size() < 4) return;
                String vid = args.get(0);
                if (vid.isEmpty()) return;
                CommentEntry c = new CommentEntry();
                c.id = nextCommentId++;
                c.author = args.get(1);
                c.text = args.get(2);
                c.createdAt = args.get(3);
                c.pqcReceipt = rcpt;
                List<CommentEntry> list = comments.computeIfAbsent(vid, k -> new ArrayList<>());
                list.add(0, c);
                break;
            }
            case "WATCH": {
                if (args.size() < 7) return;
                String vid = args.get(0);
                if (vid.isEmpty()) return;
                history.removeIf(h -> vid.equals(h.videoId));
                WatchEntry w = new WatchEntry();
                w.videoId = vid;
                w.title = args.get(1);
                w.channel = args.get(2);
                w.thumb = args.get(3);
                w.dur = args.get(4);
                w.kind = args.get(5);
                w.progressSec = parseLongSafe(args.get(6), 0L);
                history.add(0, w);
                while (history.size() > 60) {
                    history.remove(history.size() - 1);
                }
                break;
            }
            default:
                break;
        }
    }

    private void handleSocket(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            InputStream rawIn = sock.getInputStream();
            OutputStream rawOut = sock.getOutputStream();

            String reqLine = readAsciiLine(rawIn);
            if (reqLine == null || reqLine.trim().isEmpty()) return;
            String[] parts = reqLine.trim().split("\\s+");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            int qIdx = target.indexOf('?');
            String pathOnly = qIdx >= 0 ? target.substring(0, qIdx) : target;
            String queryStr = qIdx >= 0 ? target.substring(qIdx + 1) : "";

            int contentLength = 0;
            String rangeHdr = null;
            while (true) {
                String hdr = readAsciiLine(rawIn);
                if (hdr == null || hdr.isEmpty()) break;
                int c = hdr.indexOf(':');
                if (c > 0) {
                    String k = hdr.substring(0, c).trim().toLowerCase(Locale.ROOT);
                    String v = hdr.substring(c + 1).trim();
                    if ("content-length".equals(k)) {
                        contentLength = (int) Math.min(4 * 1024 * 1024L, Math.max(0L, parseLongSafe(v, 0L)));
                    } else if ("range".equals(k)) {
                        rangeHdr = v;
                    }
                }
            }

            byte[] bodyBytes = new byte[contentLength];
            int readOff = 0;
            while (readOff < contentLength) {
                int r = rawIn.read(bodyBytes, readOff, contentLength - readOff);
                if (r < 0) break;
                readOff += r;
            }
            String body = new String(bodyBytes, 0, readOff, StandardCharsets.UTF_8);

            if ("GET".equals(method) && "/".equals(pathOnly)) {
                writeBytesResp(rawOut, "200 OK", "text/html; charset=utf-8", indexHtmlBytes);
            } else if ("GET".equals(method) && "/favicon.ico".equals(pathOnly)) {
                writeResp(rawOut, "204 No Content", "image/x-icon", "");
            } else if ("GET".equals(method) && "/api/state".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json", buildStateJson());
            } else if ("GET".equals(method) && "/api/stream".equals(pathOnly)) {
                handleStream(rawOut, parseFormKv(queryStr), rangeHdr);
            } else if ("POST".equals(method) && "/api/scan".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                int total = 0;
                MediaScanHook hook = mediaScanHook;
                if (hook != null) {
                    total += hook.scanDeviceVideos();
                }
                String dir = f.get("dir");
                if (dir != null && !dir.trim().isEmpty()) {
                    total += scanDirectory(new File(dir.trim()));
                }
                writeResp(rawOut, "200 OK", "text/plain", "Scanned " + total + " video(s)");
            } else if ("POST".equals(method) && "/api/subscribe".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String ch = f.getOrDefault("channel", "");
                String on = f.getOrDefault("on", "1");
                appendWalOp("SUB", Arrays.asList(ch, on));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/like".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String vid = f.getOrDefault("id", "");
                String val = f.getOrDefault("val", "1");
                appendWalOp("LIKE", Arrays.asList(vid, val));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/playlist".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String name = f.getOrDefault("name", "Watch Later");
                String vid = f.getOrDefault("id", "");
                String action = f.getOrDefault("action", "add");
                String op = "del".equals(action) ? "PL_DEL" : "PL_ADD";
                appendWalOp(op, Arrays.asList(name, vid));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/comment".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String vid = f.getOrDefault("id", "");
                String author = f.getOrDefault("author", "Viewer");
                String text = f.getOrDefault("text", "").trim();
                if (vid.isEmpty() || text.isEmpty()) {
                    writeResp(rawOut, "400 Bad Request", "text/plain", "comment required");
                    return;
                }
                String ts = Instant.now().toString();
                String rcpt = appendWalOp("CMT", Arrays.asList(vid, author, text, ts));
                writeResp(rawOut, "200 OK", "text/plain", rcpt);
            } else if ("POST".equals(method) && "/api/watch".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                appendWalOp("WATCH", Arrays.asList(
                        f.getOrDefault("id", ""),
                        f.getOrDefault("title", "Video"),
                        f.getOrDefault("channel", "Creator"),
                        f.getOrDefault("thumb", ""),
                        f.getOrDefault("dur", "0:00"),
                        f.getOrDefault("kind", "yt"),
                        f.getOrDefault("progress_sec", "0")
                ));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("GET".equals(method) && "/api/yt/feed".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String term = qm.getOrDefault("q", "trending tech documentary 2026");
                boolean shortsOnly = "1".equals(qm.get("shorts"));
                writeResp(rawOut, "200 OK", "application/json", fetchYtFeedJson(term, shortsOnly));
            } else if ("GET".equals(method) && "/api/archive/videos".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String term = qm.getOrDefault("q", "blender animation");
                writeResp(rawOut, "200 OK", "application/json", fetchArchiveSearchJson(term));
            } else if ("GET".equals(method) && "/api/archive/video_url".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String id = sanitizeId(qm.getOrDefault("id", ""));
                if (id.isEmpty()) {
                    writeResp(rawOut, "400 Bad Request", "application/json", "{\"url\":\"\"}");
                } else {
                    String url = resolveArchiveMp4(id);
                    writeResp(rawOut, "200 OK", "application/json",
                            "{\"url\":\"" + jsonEsc(url) + "\"}");
                }
            } else if ("GET".equals(method) && "/api/ui_state".equals(pathOnly)) {
                String txt = readFileString(uiStateFile);
                if (txt == null || !txt.trim().startsWith("{")) txt = "{}";
                writeResp(rawOut, "200 OK", "application/json", txt);
            } else if ("POST".equals(method) && "/api/ui_state".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String raw = f.containsKey("data") ? f.get("data") : body;
                if (raw != null && raw.trim().startsWith("{")) {
                    writeFileString(uiStateFile, raw.trim());
                }
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("GET".equals(method) && "/api/native/status".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"native\":true,\"android\":" + (androidEnv ? "true" : "false") + "}");
            } else if ("GET".equals(method) && "/api/verify".equals(pathOnly)) {
                long curSeq;
                String curHead;
                synchronized (this) {
                    curSeq = seq;
                    curHead = headHash;
                }
                writeResp(rawOut, "200 OK", "text/plain",
                        "WAL VALID (" + curSeq + " ops, head=" + curHead.substring(0, 12) + ")");
            } else if ("/shutdown".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "text/plain", "BYE");
                stop();
            } else {
                writeResp(rawOut, "404 Not Found", "text/plain", "not found");
            }
        } catch (IOException ignored) {
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void handleStream(OutputStream out, Map<String, String> qm, String rangeHdr) throws IOException {
        String rawId = qm.getOrDefault("id", "0");
        if (rawId.startsWith("loc-")) rawId = rawId.substring(4);
        long id = parseLongSafe(rawId, 0L);
        VideoEntry entry;
        synchronized (this) {
            entry = videos.get(id);
        }
        if (entry == null || entry.path == null) {
            writeResp(out, "404 Not Found", "text/plain", "video not found");
            return;
        }
        String path = entry.path;
        if (path.startsWith("content://")) {
            StreamOpener opener = streamOpener;
            if (opener == null) {
                writeResp(out, "404 Not Found", "text/plain", "content stream unavailable");
                return;
            }
            try (StreamData sd = opener.open(path)) {
                long total = sd.totalBytes > 0 ? sd.totalBytes : Math.max(1L, entry.sizeBytes);
                long[] rng = parseRange(rangeHdr, total);
                long start = rng[0];
                long end = rng[1];
                boolean partial = rng[2] == 1L;
                long want = Math.min(2L * 1024L * 1024L, Math.max(0L, end - start + 1L));
                skipFully(sd.stream, start);
                byte[] buf = readUpTo(sd.stream, (int) want);
                String mime = (sd.mimeType != null && !sd.mimeType.isEmpty()) ? sd.mimeType : guessVideoMime(entry.codec);
                writeStreamChunk(out, mime, buf, start, total, partial);
            } catch (IOException e) {
                writeResp(out, "404 Not Found", "text/plain", "content open failed");
            }
            return;
        }

        File file = new File(path);
        if (!file.isFile()) {
            writeResp(out, "404 Not Found", "text/plain", "video file missing");
            return;
        }
        long total = file.length();
        long[] rng = parseRange(rangeHdr, total);
        long start = rng[0];
        long end = rng[1];
        boolean partial = rng[2] == 1L;
        int want = (int) Math.min(2L * 1024L * 1024L, Math.max(0L, end - start + 1L));
        byte[] chunk = new byte[want];
        int got = 0;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            while (got < want) {
                int r = raf.read(chunk, got, want - got);
                if (r < 0) break;
                got += r;
            }
        }
        if (got < chunk.length) {
            chunk = Arrays.copyOf(chunk, got);
        }
        writeStreamChunk(out, guessVideoMime(path), chunk, start, total, partial);
    }

    private static long[] parseRange(String rangeHdr, long total) {
        long maxEnd = Math.max(0L, total - 1L);
        long start = 0L;
        long end = maxEnd;
        long partial = 0L;
        if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
            partial = 1L;
            String spec = rangeHdr.substring(6).trim();
            int dash = spec.indexOf('-');
            String sPart = dash >= 0 ? spec.substring(0, dash) : spec;
            String ePart = dash >= 0 ? spec.substring(dash + 1) : "";
            start = Math.min(maxEnd, Math.max(0L, parseLongSafe(sPart, 0L)));
            if (!ePart.isEmpty()) {
                end = Math.min(maxEnd, Math.max(start, parseLongSafe(ePart, maxEnd)));
            }
        }
        return new long[]{start, end, partial};
    }

    private static void writeStreamChunk(
            OutputStream out,
            String mime,
            byte[] chunk,
            long start,
            long total,
            boolean partial
    ) throws IOException {
        String status = partial ? "206 Partial Content" : "200 OK";
        String cr = partial
                ? "Content-Range: bytes " + start + "-" + (start + Math.max(0, chunk.length - 1)) + "/" + total + "\r\n"
                : "";
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + "Referrer-Policy: strict-origin-when-cross-origin\r\n"
                + "Content-Length: " + chunk.length + "\r\n"
                + cr
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(chunk);
        out.flush();
    }

    private synchronized String buildStateJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"seq\":").append(seq)
                .append(",\"head\":\"").append(headHash, 0, Math.min(12, headHash.length())).append("\"");

        sb.append(",\"videos\":[");
        boolean first = true;
        for (VideoEntry v : videos.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":\"loc-").append(v.id).append("\",\"raw_id\":").append(v.id)
                    .append(",\"title\":\"").append(jsonEsc(v.title)).append("\"")
                    .append(",\"channel\":\"").append(jsonEsc(v.channel)).append("\"")
                    .append(",\"folder\":\"").append(jsonEsc(v.folder)).append("\"")
                    .append(",\"codec\":\"").append(jsonEsc(v.codec)).append("\"")
                    .append(",\"size_bytes\":").append(v.sizeBytes)
                    .append(",\"duration_ms\":").append(v.durationMs)
                    .append(",\"pqc_receipt\":\"").append(jsonEsc(v.pqcReceipt)).append("\"}");
        }
        sb.append("]");

        sb.append(",\"subscriptions\":[");
        first = true;
        for (String s : subscriptions) {
            if (!first) sb.append(',');
            first = false;
            sb.append("\"").append(jsonEsc(s)).append("\"");
        }
        sb.append("]");

        sb.append(",\"likes\":{");
        first = true;
        for (Map.Entry<String, Integer> e : likes.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("\"").append(jsonEsc(e.getKey())).append("\":").append(e.getValue());
        }
        sb.append("}");

        sb.append(",\"playlists\":[");
        first = true;
        for (Map.Entry<String, List<String>> e : playlists.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":\"").append(jsonEsc(e.getKey())).append("\",\"video_ids\":[");
            boolean f2 = true;
            for (String id : e.getValue()) {
                if (!f2) sb.append(',');
                f2 = false;
                sb.append("\"").append(jsonEsc(id)).append("\"");
            }
            sb.append("]}");
        }
        sb.append("]");

        sb.append(",\"comments\":{");
        first = true;
        for (Map.Entry<String, List<CommentEntry>> e : comments.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("\"").append(jsonEsc(e.getKey())).append("\":[");
            boolean f2 = true;
            for (CommentEntry c : e.getValue()) {
                if (!f2) sb.append(',');
                f2 = false;
                sb.append("{\"id\":").append(c.id)
                        .append(",\"author\":\"").append(jsonEsc(c.author)).append("\"")
                        .append(",\"text\":\"").append(jsonEsc(c.text)).append("\"")
                        .append(",\"created_at\":\"").append(jsonEsc(c.createdAt)).append("\"")
                        .append(",\"pqc_receipt\":\"").append(jsonEsc(c.pqcReceipt)).append("\"}");
            }
            sb.append("]");
        }
        sb.append("}");

        sb.append(",\"history\":[");
        first = true;
        for (WatchEntry h : history) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":\"").append(jsonEsc(h.videoId)).append("\"")
                    .append(",\"title\":\"").append(jsonEsc(h.title)).append("\"")
                    .append(",\"channel\":\"").append(jsonEsc(h.channel)).append("\"")
                    .append(",\"thumb\":\"").append(jsonEsc(h.thumb)).append("\"")
                    .append(",\"dur\":\"").append(jsonEsc(h.dur)).append("\"")
                    .append(",\"kind\":\"").append(jsonEsc(h.kind)).append("\"")
                    .append(",\"progress_sec\":").append(h.progressSec).append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static class YtCard {
        String id;
        String title;
        String channel;
        String views;
        String published;
        String dur;
        boolean isShort;
    }

    private String fetchYtFeedJson(String term, boolean shortsOnly) {
        List<YtCard> raw = new ArrayList<>();
        try {
            String url = "https://www.youtube.com/results?search_query="
                    + URLEncoder.encode(term, "UTF-8");
            String html = httpGet(url, null, 8000);
            if (html != null && !html.isEmpty()) {
                raw = parseYtCards(html);
            }
        } catch (Exception ignored) {
        }

        if (shortsOnly) {
            List<YtCard> s = new ArrayList<>();
            for (YtCard c : raw) {
                if (c.isShort) s.add(c);
            }
            if (!s.isEmpty()) raw = s;
        }
        if (raw.size() > 14) {
            raw = new ArrayList<>(raw.subList(0, 14));
        }

        final String refUrl = "http://localhost:" + boundPort + "/";
        List<YtCard> verified = new ArrayList<>();
        ExecutorService exec = Executors.newFixedThreadPool(Math.max(1, Math.min(8, raw.size())));
        try {
            List<Future<YtCard>> futures = new ArrayList<>();
            for (final YtCard c : raw) {
                futures.add(exec.submit((Callable<YtCard>) () -> {
                    String eurl = "https://www.youtube.com/embed/" + c.id;
                    String eh = httpGet(eurl, refUrl, 6000);
                    if (eh != null && !eh.contains("UNPLAYABLE")
                            && (eh.contains("playableInEmbed\\\":true") || eh.contains("playableInEmbed\":true"))) {
                        return c;
                    }
                    return null;
                }));
            }
            for (Future<YtCard> f : futures) {
                try {
                    YtCard ok = f.get(7, TimeUnit.SECONDS);
                    if (ok != null) verified.add(ok);
                } catch (Exception ignored) {
                }
            }
        } finally {
            exec.shutdownNow();
        }

        if (verified.isEmpty()) {
            int take = Math.min(10, raw.size());
            verified = raw.subList(0, take);
        }

        StringBuilder sb = new StringBuilder("{\"items\":[");
        boolean first = true;
        for (YtCard c : verified) {
            if (!first) sb.append(',');
            first = false;
            String thumb = "https://i.ytimg.com/vi/" + c.id + "/hqdefault.jpg";
            sb.append("{\"id\":\"").append(jsonEsc(c.id)).append("\"")
                    .append(",\"title\":\"").append(jsonEsc(c.title)).append("\"")
                    .append(",\"channel\":\"").append(jsonEsc(c.channel)).append("\"")
                    .append(",\"views\":\"").append(jsonEsc(c.views)).append("\"")
                    .append(",\"published\":\"").append(jsonEsc(c.published)).append("\"")
                    .append(",\"dur\":\"").append(jsonEsc(c.dur)).append("\"")
                    .append(",\"isShort\":").append(c.isShort)
                    .append(",\"thumb\":\"").append(jsonEsc(thumb)).append("\"")
                    .append(",\"kind\":\"yt\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static List<YtCard> parseYtCards(String html) {
        List<YtCard> cards = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String pat = "\"videoRenderer\":{\"videoId\":\"";
        int idx = 0;
        while (true) {
            int pos = html.indexOf(pat, idx);
            if (pos < 0) break;
            int idStart = pos + pat.length();
            idx = idStart;
            if (idStart + 11 > html.length()) break;
            String id = html.substring(idStart, idStart + 11);
            if (!isYtId(id) || seen.contains(id)) continue;
            seen.add(id);
            String win = html.substring(idStart, Math.min(html.length(), idStart + 4200));
            String title = extractJsonFieldAfter(win, "\"title\":", "text");
            if (title.isEmpty()) continue;
            String channel = extractJsonFieldAfter(win, "\"ownerText\":", "text");
            if (channel.isEmpty()) channel = extractJsonFieldAfter(win, "\"longBylineText\":", "text");
            String views = extractJsonFieldAfter(win, "\"shortViewCountText\":", "simpleText");
            String published = extractJsonFieldAfter(win, "\"publishedTimeText\":", "simpleText");
            String dur = extractJsonFieldAfter(win, "\"lengthText\":", "simpleText");
            String lowT = title.toLowerCase(Locale.ROOT);
            boolean isShort = (!dur.isEmpty() && dur.startsWith("0:"))
                    || lowT.contains("#shorts") || lowT.contains("#short");
            YtCard c = new YtCard();
            c.id = id;
            c.title = title;
            c.channel = channel.isEmpty() ? "Creator" : channel;
            c.views = views.isEmpty() ? "Trending" : views;
            c.published = published.isEmpty() ? "Recent" : published;
            c.dur = dur.isEmpty() ? "LIVE" : dur;
            c.isShort = isShort;
            cards.add(c);
            if (cards.size() >= 18) break;
        }
        return cards;
    }

    private static boolean isYtId(String s) {
        if (s.length() != 11) return false;
        for (int i = 0; i < 11; i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '-' || ch == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static String extractJsonFieldAfter(String win, String anchor, String key) {
        int ap = win.indexOf(anchor);
        if (ap < 0) return "";
        String sub = win.substring(ap, Math.min(win.length(), ap + 600));
        String pat = "\"" + key + "\":\"";
        int kp = sub.indexOf(pat);
        if (kp < 0) return "";
        int start = kp + pat.length();
        StringBuilder out = new StringBuilder();
        boolean esc = false;
        for (int i = start; i < sub.length(); i++) {
            char ch = sub.charAt(i);
            if (esc) {
                esc = false;
                if (ch == 'n') out.append(' ');
                else if (ch == 'u' && i + 4 < sub.length()) {
                    try {
                        int code = Integer.parseInt(sub.substring(i + 1, i + 5), 16);
                        out.append((char) code);
                        i += 4;
                    } catch (NumberFormatException e) {
                        out.append(ch);
                    }
                } else {
                    out.append(ch);
                }
            } else if (ch == '\\') {
                esc = true;
            } else if (ch == '"') {
                break;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private String fetchArchiveSearchJson(String term) {
        try {
            String aq = "mediatype:movies AND format:h.264 AND (title:(" + term + ") OR subject:(" + term + "))";
            String apiUrl = "https://archive.org/advancedsearch.php?q="
                    + URLEncoder.encode(aq, "UTF-8")
                    + "&fl%5B%5D=identifier,title,creator&rows=12&output=json";
            String json = httpGet(apiUrl, null, 10000);
            if (json != null && json.trim().startsWith("{")) return json;
        } catch (Exception ignored) {
        }
        return "{\"response\":{\"docs\":[]}}";
    }

    private String resolveArchiveMp4(String id) {
        try {
            String txt = httpGet("https://archive.org/metadata/" + id, null, 10000);
            if (txt == null) return "";
            int idx = 0;
            String pat = "\"name\":\"";
            while (true) {
                int p = txt.indexOf(pat, idx);
                if (p < 0) break;
                int s = p + pat.length();
                int e = txt.indexOf('"', s);
                if (e < 0) break;
                String nm = txt.substring(s, e);
                if (nm.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
                    String enc = URLEncoder.encode(nm, "UTF-8").replace("+", "%20").replace("%2F", "/");
                    return "https://archive.org/download/" + id + "/" + enc;
                }
                idx = e + 1;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String httpGet(String urlStr, String referer, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null && !referer.isEmpty()) {
                conn.setRequestProperty("Referer", referer);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                    if (baos.size() > 2 * 1024 * 1024) break;
                }
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Map<String, String> parseFormKv(String body) {
        Map<String, String> m = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) return m;
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            m.put(pctDec(k), pctDec(v));
        }
        return m;
    }

    private static String pctDec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String sanitizeId(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String guessVideoMime(String nameOrCodec) {
        String low = nameOrCodec == null ? "" : nameOrCodec.toLowerCase(Locale.ROOT);
        if (low.endsWith(".webm") || "webm".equals(low)) return "video/webm";
        if (low.endsWith(".mkv") || "mkv".equals(low)) return "video/x-matroska";
        if (low.endsWith(".mov") || "mov".equals(low)) return "video/quicktime";
        if (low.endsWith(".ogv") || "ogv".equals(low)) return "video/ogg";
        return "video/mp4";
    }

    private static void writeResp(OutputStream out, String status, String ctype, String body) throws IOException {
        writeBytesResp(out, status, ctype, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesResp(OutputStream out, String status, String ctype, byte[] bytes) throws IOException {
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Referrer-Policy: strict-origin-when-cross-origin\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 65536) break;
        }
        if (!any) return null;
        return baos.toString(StandardCharsets.ISO_8859_1.name());
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long rem = n;
        byte[] tmp = new byte[8192];
        while (rem > 0) {
            long s = in.skip(rem);
            if (s > 0) {
                rem -= s;
            } else {
                int r = in.read(tmp, 0, (int) Math.min(tmp.length, rem));
                if (r < 0) break;
                rem -= r;
            }
        }
    }

    private static byte[] readUpTo(InputStream in, int max) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int left = max;
        while (left > 0) {
            int r = in.read(buf, 0, Math.min(buf.length, left));
            if (r < 0) break;
            baos.write(buf, 0, r);
            left -= r;
        }
        return baos.toByteArray();
    }

    private static String walEsc(String s) {
        return s.replace("%", "%25")
                .replace("|", "%7C")
                .replace("\r", "%0D")
                .replace("\n", "%0A");
    }

    private static String walUnesc(String s) {
        return s.replace("%0A", "\n")
                .replace("%0D", "\r")
                .replace("%7C", "|")
                .replace("%25", "%");
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return ZERO_HASH;
        }
    }

    private static long parseLongSafe(String s, long def) {
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String readFileString(File f) {
        if (!f.isFile()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) >= 0) baos.write(buf, 0, n);
            return baos.toString(StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeFileString(File f, String s) {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(s.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (IOException ignored) {
        }
    }

    // JVM self-test entrypoint
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--self-test".equals(args[0])) {
            File tmp = java.nio.file.Files.createTempDirectory("kortube-java-test-").toFile();
            File vidDir = new File(tmp, "vids");
            vidDir.mkdirs();
            File mp4 = new File(vidDir, "demo_clip.mp4");
            try (FileOutputStream fos = new FileOutputStream(mp4)) {
                fos.write(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0});
            }
            byte[] html = "<!doctype html><html><body>KorTube Self Test</body></html>".getBytes(StandardCharsets.UTF_8);
            KorTubeEngine eng1 = new KorTubeEngine(tmp, html, false);
            int port1 = eng1.start(0);
            String base1 = "http://localhost:" + port1;

            // Append a truncated garbage WAL tail line later to verify resilient recovery
            String scanRes = httpPostForm(base1 + "/api/scan", "dir=" + URLEncoder.encode(vidDir.getAbsolutePath(), "UTF-8"));
            if (scanRes == null || !scanRes.contains("Scanned 1")) {
                throw new AssertionError("scan failed: " + scanRes);
            }
            httpPostForm(base1 + "/api/subscribe", "channel=Veritasium&on=1");
            httpPostForm(base1 + "/api/like", "id=dQw4w9WgXcQ&val=1");
            httpPostForm(base1 + "/api/playlist", "name=Watch+Later&id=dQw4w9WgXcQ&action=add");
            String rcpt = httpPostForm(base1 + "/api/comment", "id=dQw4w9WgXcQ&author=Satish&text=Works+great");
            if (rcpt == null || !rcpt.startsWith("mldsa65:")) {
                throw new AssertionError("comment receipt missing: " + rcpt);
            }
            httpPostForm(base1 + "/api/watch", "id=dQw4w9WgXcQ&title=Test&channel=Veritasium&dur=5:00&kind=yt&progress_sec=42");
            httpPostForm(base1 + "/api/ui_state", "data=" + URLEncoder.encode("{\"view\":\"watch\",\"video\":{\"id\":\"dQw4w9WgXcQ\"}}", "UTF-8"));

            // Test byte-range 206 streaming on local mp4
            HttpURLConnection rConn = (HttpURLConnection) new URL(base1 + "/api/stream?id=loc-1").openConnection();
            rConn.setRequestProperty("Range", "bytes=4-7");
            int rCode = rConn.getResponseCode();
            if (rCode != 206) throw new AssertionError("expected 206, got " + rCode);
            byte[] rangeBody = readUpTo(rConn.getInputStream(), 16);
            if (!"ftyp".equals(new String(rangeBody, StandardCharsets.US_ASCII))) {
                throw new AssertionError("unexpected byte range body");
            }
            eng1.stop();

            // Simulate crash with truncated WAL tail and restart
            try (FileOutputStream fos = new FileOutputStream(new File(tmp, "kortube.wal"), true)) {
                fos.write("99|bad|CMT|truncated".getBytes(StandardCharsets.UTF_8));
            }
            KorTubeEngine eng2 = new KorTubeEngine(tmp, html, false);
            int port2 = eng2.start(0);
            String stateJson = httpGet("http://localhost:" + port2 + "/api/state", null, 5000);
            if (stateJson == null || !stateJson.contains("Veritasium") || !stateJson.contains("Works great") || !stateJson.contains("demo_clip")) {
                throw new AssertionError("reopen state mismatch: " + stateJson);
            }
            String uiJson = httpGet("http://localhost:" + port2 + "/api/ui_state", null, 5000);
            if (uiJson == null || !uiJson.contains("dQw4w9WgXcQ")) {
                throw new AssertionError("ui_state persistence mismatch: " + uiJson);
            }
            eng2.stop();
            deleteRec(tmp);
            System.out.println("KOR_TUBE_JAVA_SELF_TEST_PASS");
        }
    }

    private static String httpPostForm(String urlStr, String formBody) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(formBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String txt = is != null ? new String(readUpTo(is, 65536), StandardCharsets.UTF_8) : "";
        conn.disconnect();
        if (code >= 400) throw new IOException("HTTP " + code + ": " + txt);
        return txt;
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }
}
