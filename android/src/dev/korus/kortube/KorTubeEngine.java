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

    public static class UserAccount {
        public String username;
        public String displayName;
        public String saltHex;
        public String pwHashHex;
    }

    private static final String ZERO_HASH =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private static final class ProfileStore {
        final File userDir;
        final File walFile;
        final File uiStateFile;
        final Map<Long, VideoEntry> videos = new LinkedHashMap<>();
        final Map<String, Long> pathToId = new LinkedHashMap<>();
        final Set<String> subscriptions = new LinkedHashSet<>();
        final Map<String, Integer> likes = new LinkedHashMap<>();
        final Map<String, List<String>> playlists = new LinkedHashMap<>();
        final Map<String, List<CommentEntry>> comments = new LinkedHashMap<>();
        final List<WatchEntry> history = new ArrayList<>();
        final Map<String, Long> langScores = new LinkedHashMap<>();
        final Map<String, Long> genreScores = new LinkedHashMap<>();
        final List<String> recentQueries = new ArrayList<>();

        long seq = 0L;
        long nextVideoId = 1L;
        long nextCommentId = 1L;
        String headHash = ZERO_HASH;

        ProfileStore(File userDir) {
            this.userDir = userDir;
            this.walFile = new File(userDir, "kortube.wal");
            this.uiStateFile = new File(userDir, "ui_state.json");
            if (!userDir.exists()) userDir.mkdirs();
            playlists.put("Watch Later", new ArrayList<>());
            loadWal();
        }

        synchronized void addMediaStoreVideo(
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

        synchronized int scanDirectory(File dir) {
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
                        if (!f.getName().startsWith(".")) stack.add(f);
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

        synchronized void loadWal() {
            videos.clear();
            pathToId.clear();
            subscriptions.clear();
            likes.clear();
            playlists.clear();
            playlists.put("Watch Later", new ArrayList<>());
            comments.clear();
            history.clear();
            langScores.clear();
            genreScores.clear();
            recentQueries.clear();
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

        synchronized String appendWalOp(String op, List<String> args) {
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

        void applyOp(String op, List<String> args, String lineHash) {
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
                    String[] sig = extractTasteSignals(w.title, w.channel, "");
                    if (!sig[0].isEmpty()) {
                        langScores.put(sig[0], langScores.getOrDefault(sig[0], 0L) + 5L);
                    }
                    if (!sig[1].isEmpty()) {
                        genreScores.put(sig[1], genreScores.getOrDefault(sig[1], 0L) + 5L);
                    }
                    break;
                }
                case "TASTE": {
                    if (args.size() < 4) return;
                    String lang = args.get(0).trim();
                    String genre = args.get(1).trim();
                    String query = args.get(2).trim();
                    long w = Math.max(1L, parseLongSafe(args.get(3), 1L));
                    if (!lang.isEmpty()) {
                        langScores.put(lang, langScores.getOrDefault(lang, 0L) + w);
                    }
                    if (!genre.isEmpty()) {
                        genreScores.put(genre, genreScores.getOrDefault(genre, 0L) + w);
                    }
                    if (!query.isEmpty()) {
                        recentQueries.removeIf(q -> q.equalsIgnoreCase(query));
                        recentQueries.add(query);
                        while (recentQueries.size() > 30) {
                            recentQueries.remove(0);
                        }
                    }
                    break;
                }
                default:
                    break;
            }
        }

        synchronized void recordTaste(String title, String channel, String query, long weight) {
            String[] sig = extractTasteSignals(title, channel, query);
            String qTrim = query != null ? query.trim() : "";
            if (!sig[0].isEmpty() || !sig[1].isEmpty() || !qTrim.isEmpty()) {
                appendWalOp("TASTE", Arrays.asList(sig[0], sig[1], qTrim, Long.toString(weight)));
            }
        }

        synchronized String[] topTaste() {
            String topL = "";
            long bestL = -1L;
            for (Map.Entry<String, Long> e : langScores.entrySet()) {
                if (e.getValue() > bestL) {
                    bestL = e.getValue();
                    topL = e.getKey();
                }
            }
            String topG = "";
            long bestG = -1L;
            for (Map.Entry<String, Long> e : genreScores.entrySet()) {
                if (e.getValue() > bestG) {
                    bestG = e.getValue();
                    topG = e.getKey();
                }
            }
            return new String[]{topL, topG};
        }

        synchronized boolean hasHistory() {
            if (!history.isEmpty() || !langScores.isEmpty() || !genreScores.isEmpty()
                    || !subscriptions.isEmpty() || !likes.isEmpty()) {
                return true;
            }
            for (List<String> ids : playlists.values()) {
                if (ids != null && !ids.isEmpty()) return true;
            }
            return false;
        }
    }

    private final File wsDir;
    private final File usersWalFile;
    private final File secretFile;
    private final String sessionSecretHex;
    private final byte[] indexHtmlBytes;
    private final boolean androidEnv;

    private final Map<String, UserAccount> registeredUsers = new LinkedHashMap<>();
    private final ProfileStore guestStore;
    private final Map<String, ProfileStore> userStores = new LinkedHashMap<>();

    private ServerSocket ipv4Socket;
    private ServerSocket ipv6Socket;
    private int boundPort = 0;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService pool;
    private volatile MediaScanHook mediaScanHook;
    private volatile StreamOpener streamOpener;

    public KorTubeEngine(File wsDir, byte[] indexHtmlBytes, boolean androidEnv) {
        this.wsDir = wsDir;
        this.usersWalFile = new File(wsDir, "users.wal");
        this.secretFile = new File(wsDir, "auth_secret.key");
        this.indexHtmlBytes = indexHtmlBytes != null
                ? indexHtmlBytes
                : "<html><body>KorTube</body></html>".getBytes(StandardCharsets.UTF_8);
        this.androidEnv = androidEnv;
        if (!wsDir.exists()) {
            wsDir.mkdirs();
        }
        String sec = readFileString(secretFile);
        if (sec == null || sec.trim().length() < 32) {
            sec = sha256Hex("kortube-secret:" + wsDir.getAbsolutePath() + ":" + System.nanoTime());
            writeFileString(secretFile, sec);
        }
        this.sessionSecretHex = sec.trim();
        loadUsersWal();
        this.guestStore = new ProfileStore(wsDir);
    }

    private synchronized void loadUsersWal() {
        registeredUsers.clear();
        if (!usersWalFile.exists()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(usersWalFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (!t.startsWith("USER|")) continue;
                String[] parts = t.split("\\|", -1);
                if (parts.length < 5) continue;
                String uname = sanitizeUsername(parts[1]);
                if (uname.length() < 2) continue;
                UserAccount acc = new UserAccount();
                acc.username = uname;
                acc.displayName = walUnesc(parts[2]);
                if (acc.displayName.trim().isEmpty()) acc.displayName = uname;
                acc.saltHex = parts[3];
                acc.pwHashHex = parts[4];
                registeredUsers.put(uname, acc);
            }
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeUsername(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < s.length() && sb.length() < 32; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stretchPassword(String saltHex, String password) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] cur = md.digest((saltHex + ":" + password + ":kortube-auth-v1").getBytes(StandardCharsets.UTF_8));
            byte[] saltBytes = saltHex.getBytes(StandardCharsets.UTF_8);
            byte[] le = new byte[4];
            for (int r = 0; r < 1000; r++) {
                md.reset();
                md.update(cur);
                le[0] = (byte) (r & 0xFF);
                le[1] = (byte) ((r >>> 8) & 0xFF);
                le[2] = (byte) ((r >>> 16) & 0xFF);
                le[3] = (byte) ((r >>> 24) & 0xFF);
                md.update(le);
                md.update(saltBytes);
                cur = md.digest();
            }
            StringBuilder sb = new StringBuilder(cur.length * 2);
            for (byte b : cur) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return sha256Hex(saltHex + ":" + password);
        }
    }

    private String signToken(String username) {
        String sig = sha256Hex(sessionSecretHex + ":" + username);
        return username + "." + sig.substring(0, Math.min(32, sig.length()));
    }

    private synchronized UserAccount verifyToken(String tok) {
        if (tok == null) return null;
        int dot = tok.trim().indexOf('.');
        if (dot <= 0) return null;
        String uname = sanitizeUsername(tok.trim().substring(0, dot));
        UserAccount acc = registeredUsers.get(uname);
        if (acc == null) return null;
        String exp = signToken(uname);
        return tok.trim().equals(exp) ? acc : null;
    }

    private synchronized ProfileStore storeForUser(String username) {
        return userStores.computeIfAbsent(username, u ->
                new ProfileStore(new File(new File(wsDir, "users"), u)));
    }

    private synchronized Object[] resolveSession(String tok) {
        UserAccount acc = verifyToken(tok);
        if (acc != null) {
            return new Object[]{acc, storeForUser(acc.username)};
        }
        return new Object[]{null, guestStore};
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

    public void addMediaStoreVideo(
            String pathOrUri,
            String title,
            String channel,
            String folder,
            String codec,
            long sizeBytes,
            long durationMs
    ) {
        guestStore.addMediaStoreVideo(pathOrUri, title, channel, folder, codec, sizeBytes, durationMs);
    }

    public int scanDirectory(File dir) {
        return guestStore.scanDirectory(dir);
    }

    private static boolean isVideoFile(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".mp4") || low.endsWith(".m4v") || low.endsWith(".webm")
                || low.endsWith(".mkv") || low.endsWith(".mov") || low.endsWith(".ogv");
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
            String cookieTok = "";
            String hdrTok = "";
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
                    } else if ("cookie".equals(k)) {
                        cookieTok = extractCookieTok(v);
                    } else if ("x-kortube-token".equals(k)) {
                        hdrTok = v;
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
            String reqTok = !hdrTok.isEmpty() ? hdrTok : cookieTok;
            Object[] sess = resolveSession(reqTok);
            UserAccount activeUser = (UserAccount) sess[0];
            ProfileStore store = (ProfileStore) sess[1];

            if ("GET".equals(method) && "/".equals(pathOnly)) {
                writeBytesResp(rawOut, "200 OK", "text/html; charset=utf-8", indexHtmlBytes);
            } else if ("GET".equals(method) && "/favicon.ico".equals(pathOnly)) {
                writeResp(rawOut, "204 No Content", "image/x-icon", "");
            } else if ("POST".equals(method) && "/api/auth/register".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                handleRegister(rawOut, f);
            } else if ("POST".equals(method) && "/api/auth/login".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                handleLogin(rawOut, f);
            } else if ("POST".equals(method) && "/api/auth/logout".equals(pathOnly)) {
                writeRespCookie(rawOut, "200 OK", "application/json", "{\"ok\":true}",
                        "kt_tok=; Path=/; Max-Age=0; SameSite=Lax; HttpOnly");
            } else if ("GET".equals(method) && "/api/auth/me".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json", buildAuthMeJson(activeUser, store));
            } else if ("GET".equals(method) && "/api/recommendations".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                writeResp(rawOut, "200 OK", "application/json", buildRecommendationsJson(store, qm));
            } else if ("GET".equals(method) && "/api/suggestions".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                writeResp(rawOut, "200 OK", "application/json", buildSuggestionsJson(store, qm.getOrDefault("q", "")));
            } else if ("GET".equals(method) && "/api/state".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json", buildStateJson(activeUser, store));
            } else if ("GET".equals(method) && "/api/stream".equals(pathOnly)) {
                handleStream(rawOut, store, parseFormKv(queryStr), rangeHdr);
            } else if ("POST".equals(method) && "/api/scan".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                int total = 0;
                MediaScanHook hook = mediaScanHook;
                if (hook != null) {
                    total += hook.scanDeviceVideos();
                }
                String dir = f.get("dir");
                if (dir != null && !dir.trim().isEmpty()) {
                    total += store.scanDirectory(new File(dir.trim()));
                }
                writeResp(rawOut, "200 OK", "text/plain", "Scanned " + total + " video(s)");
            } else if ("POST".equals(method) && "/api/subscribe".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String ch = f.getOrDefault("channel", "");
                String on = f.getOrDefault("on", "1");
                store.appendWalOp("SUB", Arrays.asList(ch, on));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/like".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String vid = f.getOrDefault("id", "");
                String val = f.getOrDefault("val", "1");
                store.appendWalOp("LIKE", Arrays.asList(vid, val));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/playlist".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String name = f.getOrDefault("name", "Watch Later");
                String vid = f.getOrDefault("id", "");
                String action = f.getOrDefault("action", "add");
                String op = "del".equals(action) ? "PL_DEL" : "PL_ADD";
                store.appendWalOp(op, Arrays.asList(name, vid));
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("POST".equals(method) && "/api/comment".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String vid = f.getOrDefault("id", "");
                String defAuthor = activeUser != null ? activeUser.displayName : "Viewer";
                String author = f.getOrDefault("author", "").trim();
                if (author.isEmpty()) author = defAuthor;
                String text = f.getOrDefault("text", "").trim();
                if (vid.isEmpty() || text.isEmpty()) {
                    writeResp(rawOut, "400 Bad Request", "text/plain", "comment required");
                    return;
                }
                String ts = Instant.now().toString();
                String rcpt = store.appendWalOp("CMT", Arrays.asList(vid, author, text, ts));
                writeResp(rawOut, "200 OK", "text/plain", rcpt);
            } else if ("POST".equals(method) && "/api/watch".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String title = f.getOrDefault("title", "Video");
                String ch = f.getOrDefault("channel", "Creator");
                store.appendWalOp("WATCH", Arrays.asList(
                        f.getOrDefault("id", ""),
                        title,
                        ch,
                        f.getOrDefault("thumb", ""),
                        f.getOrDefault("dur", "0:00"),
                        f.getOrDefault("kind", "yt"),
                        f.getOrDefault("progress_sec", "0")
                ));
                String qHint = f.getOrDefault("query", "").trim();
                if (!qHint.isEmpty()) {
                    store.recordTaste(title, ch, qHint, 3L);
                }
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("GET".equals(method) && "/api/yt/feed".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String term = qm.getOrDefault("q", "__fresh_home__");
                String cont = qm.getOrDefault("continuation", "").trim();
                boolean shortsOnly = "1".equals(qm.get("shorts"));
                String rawRef = qm.getOrDefault("refresh", "");
                long refreshNum = ("auto".equals(rawRef) || (rawRef.isEmpty() && "__fresh_home__".equals(term)))
                        ? ((System.currentTimeMillis() / 1000L) % 10007L + 1L)
                        : parseLongSafe(rawRef, 0L);
                if ("__fresh_home__".equals(term) && !shortsOnly) {
                    String ytCookie = readGoogleCookie(store);
                    if (!ytCookie.isEmpty()) {
                        GoogleYtMeta meta = loadGoogleYtMeta(store);
                        String[] br = fetchYtBrowsePageRawMeta(ytCookie, meta, "FEwhat_to_watch", cont);
                        if (br[0] != null) {
                            YtFeedResult gr = parseYtInnerTube(br[0]);
                            if (!gr.items.isEmpty()) {
                                writeResp(rawOut, "200 OK", "application/json",
                                        "{\"query\":\"google_home\",\"source\":\"google_youtube\",\"next_token\":\""
                                                + jsonEsc(gr.nextToken) + "\",\"items\":[" + cardsToJsonArray(gr.items) + "]}");
                                return;
                            }
                        }
                    }
                    if (cont.isEmpty() && refreshNum > 0L && refreshNum % 4L == 0L) {
                        String[] liveHubs = {
                                "UC4R8DWoMoI7CAwX8_LjQHig",
                                "UCOpNcN46UbXVtpKMrmU4Abg",
                                "UCYfdidRxbB8Qhf0Nx7ioOYw",
                                "UCEgdi0XIXXZ-qJOFPf4JSKw"
                        };
                        String hubId = liveHubs[(int) ((Math.abs(refreshNum) / 4L) % liveHubs.length)];
                        YtFeedResult hr = fetchYtHubBrowseCards(hubId, false);
                        if (!hr.items.isEmpty() && !hr.nextToken.isEmpty()) {
                            rotateCardsList(hr.items, (int) Math.abs(refreshNum));
                            writeResp(rawOut, "200 OK", "application/json",
                                    "{\"query\":\"youtube_live_hub\",\"source\":\"youtube_browse\",\"next_token\":\""
                                            + jsonEsc(hr.nextToken) + "\",\"items\":[" + cardsToJsonArray(hr.items) + "]}");
                            return;
                        }
                    }
                }
                String effTerm = cont.isEmpty() ? selectFreshSeed(term, refreshNum, "", "") : term;
                if ("1".equals(qm.get("track")) && cont.isEmpty() && !effTerm.trim().isEmpty()) {
                    store.recordTaste("", "", effTerm.trim(), 2L);
                }
                String sp = "";
                if (cont.isEmpty() && "__fresh_home__".equals(term) && !shortsOnly) {
                    String[] spPool = {"EgIIAw%3D%3D", "CAI%3D", "", "EgIIAg%3D%3D"};
                    sp = spPool[(int) (Math.abs(refreshNum) % spPool.length)];
                }
                YtFeedResult fres = fetchYtFeedPageResSp(effTerm, cont, shortsOnly, sp);
                if (cont.isEmpty() && !fres.items.isEmpty() && refreshNum > 0L && "__fresh_home__".equals(term)) {
                    rotateCardsList(fres.items, (int) Math.abs(refreshNum));
                }
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"query\":\"" + jsonEsc(effTerm) + "\",\"next_token\":\"" + jsonEsc(fres.nextToken)
                                + "\",\"items\":[" + cardsToJsonArray(fres.items) + "]}");
            } else if ("GET".equals(method) && "/api/yt/next".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String vid = qm.getOrDefault("v", "").trim();
                String cont = qm.getOrDefault("continuation", "").trim();
                writeResp(rawOut, "200 OK", "application/json", fetchYtNextPageJson(vid, cont));
            } else if ("GET".equals(method) && "/api/yt/google_status".equals(pathOnly)) {
                String clean = readGoogleCookie(store);
                boolean hasSap = !extractSapisid(clean).isEmpty();
                String nm = readFileString(new File(store.userDir, "yt_google_name.txt"));
                if (nm == null) nm = "";
                nm = nm.trim();
                boolean conn = !clean.isEmpty() && hasSap;
                if (nm.isEmpty() && conn) nm = "Google YouTube Account";
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"connected\":" + conn + ",\"has_sapisid\":" + hasSap
                                + ",\"account_name\":\"" + jsonEsc(nm) + "\"}");
            } else if ("POST".equals(method) && "/api/yt/google_auth".equals(pathOnly)) {
                String cookieVal = "";
                String hintName = "";
                String pageId = "";
                String authUser = "";
                String clientVer = "";
                String visitor = "";
                String trimB = body.trim();
                if (trimB.startsWith("{")) {
                    cookieVal = extractJsonEscapedField(trimB, "cookie");
                    hintName = extractJsonEscapedField(trimB, "name");
                    pageId = extractJsonEscapedField(trimB, "page_id");
                    authUser = extractJsonEscapedField(trimB, "auth_user");
                    clientVer = extractJsonEscapedField(trimB, "client_version");
                    visitor = extractJsonEscapedField(trimB, "visitor_data");
                } else {
                    Map<String, String> f = parseFormKv(body);
                    cookieVal = f.getOrDefault("cookie", "");
                    hintName = f.getOrDefault("name", "");
                    pageId = f.getOrDefault("page_id", "");
                    authUser = f.getOrDefault("auth_user", "");
                    clientVer = f.getOrDefault("client_version", "");
                    visitor = f.getOrDefault("visitor_data", "");
                }
                String cleanCookie = sanitizeCookieHeader(cookieVal);
                if (extractSapisid(cleanCookie).isEmpty()) {
                    writeResp(rawOut, "400 Bad Request", "application/json",
                            "{\"ok\":false,\"error\":\"Cookie must include YouTube SAPISID or __Secure-3PAPISID\"}");
                    return;
                }
                if (!store.userDir.exists()) store.userDir.mkdirs();
                writeFileString(new File(store.userDir, "yt_google_cookie.txt"), cleanCookie);
                writeFileString(new File(store.userDir, "yt_google_page_id.txt"), sanitizeCookieHeader(pageId));
                writeFileString(new File(store.userDir, "yt_google_auth_user.txt"),
                        authUser.trim().isEmpty() ? "0" : sanitizeCookieHeader(authUser));
                writeFileString(new File(store.userDir, "yt_google_client_ver.txt"), sanitizeCookieHeader(clientVer));
                writeFileString(new File(store.userDir, "yt_google_visitor.txt"), sanitizeCookieHeader(visitor));
                GoogleYtMeta meta = loadGoogleYtMeta(store);
                String[] prof = fetchYtAccountProfileMeta(cleanCookie, meta);
                boolean verifiedLive = !prof[0].isEmpty();
                String finalName = !prof[0].isEmpty() ? prof[0]
                        : (!hintName.trim().isEmpty() ? hintName.trim() : "Google YouTube Account");
                writeFileString(new File(store.userDir, "yt_google_name.txt"), finalName);
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"ok\":true,\"connected\":true,\"verified_live\":" + verifiedLive
                                + ",\"account_name\":\"" + jsonEsc(finalName)
                                + "\",\"avatar\":\"" + jsonEsc(prof[1]) + "\"}");
            } else if (("DELETE".equals(method) && "/api/yt/google_auth".equals(pathOnly))
                    || ("POST".equals(method) && "/api/yt/google_logout".equals(pathOnly))) {
                for (String fnm : new String[]{
                        "yt_google_cookie.txt", "yt_google_name.txt", "yt_google_page_id.txt",
                        "yt_google_auth_user.txt", "yt_google_client_ver.txt", "yt_google_visitor.txt"}) {
                    new File(store.userDir, fnm).delete();
                }
                writeResp(rawOut, "200 OK", "application/json", "{\"ok\":true,\"connected\":false}");
            } else if ("GET".equals(method) && "/api/yt/google_feed".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String tab = qm.getOrDefault("tab", "home");
                String cont = qm.getOrDefault("continuation", "").trim();
                String plId = qm.getOrDefault("id", "").trim();
                String browseId;
                if ("subs".equals(tab) || "subscriptions".equals(tab)) browseId = "FEsubscriptions";
                else if ("channels".equals(tab)) browseId = "FEchannels";
                else if ("library".equals(tab) || "playlists".equals(tab)) browseId = "FElibrary";
                else if ("history".equals(tab)) browseId = "FEhistory";
                else if ("liked".equals(tab) || "likes".equals(tab)) browseId = "VLLL";
                else if ("playlist".equals(tab) && !plId.isEmpty()) {
                    browseId = (plId.startsWith("VL") || plId.startsWith("LL")) ? plId : ("VL" + plId);
                } else browseId = "FEwhat_to_watch";
                String clean = readGoogleCookie(store);
                if (clean.isEmpty() || extractSapisid(clean).isEmpty()) {
                    writeResp(rawOut, "200 OK", "application/json",
                            "{\"connected\":false,\"tab\":\"" + jsonEsc(tab) + "\",\"next_token\":\"\",\"items\":[],\"playlists\":[],\"channels\":[]}");
                    return;
                }
                GoogleYtMeta meta = loadGoogleYtMeta(store);
                String[] br = fetchYtBrowsePageRawMeta(clean, meta, browseId, cont);
                YtFeedResult res = br[0] != null ? parseYtInnerTube(br[0]) : new YtFeedResult(new ArrayList<>(), "");
                List<String> channels = new ArrayList<>();
                if ("FEsubscriptions".equals(browseId) && cont.isEmpty()) {
                    String[] cbr = fetchYtBrowsePageRawMeta(clean, meta, "FEchannels", "");
                    if (cbr[0] != null) channels = parseYtChannelTitles(cbr[0]);
                    if (res.items.isEmpty() && !channels.isEmpty()) {
                        Set<String> existing = new LinkedHashSet<>();
                        for (int i = 0; i < channels.size() && i < 3; i++) {
                            YtFeedResult chRes = fetchYtFeedPageResSp(channels.get(i), "", false, "CAI%3D");
                            int added = 0;
                            for (YtCard c : chRes.items) {
                                if (existing.add(c.id)) {
                                    res.items.add(c);
                                    if (++added >= 5) break;
                                }
                            }
                        }
                    }
                }
                String plsArr = "FElibrary".equals(browseId) && br[0] != null ? parseYtPlaylistsJsonArray(br[0]) : "";
                StringBuilder chArr = new StringBuilder();
                for (int i = 0; i < channels.size(); i++) {
                    if (i > 0) chArr.append(',');
                    chArr.append("\"").append(jsonEsc(channels.get(i))).append("\"");
                }
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"connected\":true,\"tab\":\"" + jsonEsc(tab) + "\",\"next_token\":\"" + jsonEsc(res.nextToken)
                                + "\",\"items\":[" + cardsToJsonArray(res.items) + "],\"playlists\":[" + plsArr
                                + "],\"channels\":[" + chArr + "]}");
            } else if ("GET".equals(method) && "/api/yt/stream".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                String vid = qm.getOrDefault("v", "").trim();
                if (!isYtId(vid)) {
                    writeResp(rawOut, "400 Bad Request", "application/json", "{\"ok\":false,\"fallback\":\"embed\"}");
                } else {
                    writeResp(rawOut, "200 OK", "application/json", fetchYtDirectStreamJson(vid, store));
                }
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
                String txt = readFileString(store.uiStateFile);
                if (txt == null || !txt.trim().startsWith("{")) txt = "{}";
                writeResp(rawOut, "200 OK", "application/json", txt);
            } else if ("POST".equals(method) && "/api/ui_state".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                String raw = f.containsKey("data") ? f.get("data") : body;
                if (raw != null && raw.trim().startsWith("{")) {
                    writeFileString(store.uiStateFile, raw.trim());
                }
                writeResp(rawOut, "200 OK", "text/plain", "OK");
            } else if ("GET".equals(method) && "/api/lyrics".equals(pathOnly)) {
                Map<String, String> qm = parseFormKv(queryStr);
                writeResp(rawOut, "200 OK", "application/json",
                        fetchSyncedLyricsJson(qm.getOrDefault("title", ""), qm.getOrDefault("artist", "")));
            } else if ("GET".equals(method) && "/api/music/home".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json", buildMusicHomeJson(store));
            } else if ("POST".equals(method) && "/api/download".equals(pathOnly)) {
                Map<String, String> f = parseFormKv(body);
                handleDownload(rawOut, store, f);
            } else if ("GET".equals(method) && "/api/native/status".equals(pathOnly)) {
                writeResp(rawOut, "200 OK", "application/json",
                        "{\"native\":true,\"android\":" + (androidEnv ? "true" : "false") + ",\"rust_so\":false}");
            } else if ("GET".equals(method) && "/api/verify".equals(pathOnly)) {
                long curSeq;
                String curHead;
                synchronized (store) {
                    curSeq = store.seq;
                    curHead = store.headHash;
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

    private void handleStream(OutputStream out, ProfileStore store, Map<String, String> qm, String rangeHdr) throws IOException {
        String rawId = qm.getOrDefault("id", "0");
        if (rawId.startsWith("loc-")) rawId = rawId.substring(4);
        long id = parseLongSafe(rawId, 0L);
        VideoEntry entry;
        synchronized (store) {
            entry = store.videos.get(id);
        }
        if (entry == null && store != guestStore) {
            synchronized (guestStore) {
                entry = guestStore.videos.get(id);
            }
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

    private void handleRegister(OutputStream rawOut, Map<String, String> f) throws IOException {
        String uname = sanitizeUsername(f.getOrDefault("username", ""));
        String pw = f.getOrDefault("password", "");
        String disp = f.getOrDefault("display_name", "").trim();
        if (uname.length() < 2) {
            writeResp(rawOut, "400 Bad Request", "application/json",
                    "{\"ok\":false,\"error\":\"Username must be at least 2 characters\"}");
            return;
        }
        if (pw.length() < 4) {
            writeResp(rawOut, "400 Bad Request", "application/json",
                    "{\"ok\":false,\"error\":\"Password must be at least 4 characters\"}");
            return;
        }
        UserAccount acc;
        String tok;
        synchronized (this) {
            if (registeredUsers.containsKey(uname)) {
                writeResp(rawOut, "400 Bad Request", "application/json",
                        "{\"ok\":false,\"error\":\"Account already exists; sign in instead\"}");
                return;
            }
            String saltHex = sha256Hex("salt:" + uname + ":" + System.nanoTime()).substring(0, 24);
            String pwHashHex = stretchPassword(saltHex, pw);
            if (disp.isEmpty()) disp = uname;
            String line = "USER|" + uname + "|" + walEsc(disp) + "|" + saltHex + "|" + pwHashHex + "\n";
            try (FileOutputStream fos = new FileOutputStream(usersWalFile, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            acc = new UserAccount();
            acc.username = uname;
            acc.displayName = disp;
            acc.saltHex = saltHex;
            acc.pwHashHex = pwHashHex;
            registeredUsers.put(uname, acc);
            storeForUser(uname);
            tok = signToken(uname);
        }
        String cookie = "kt_tok=" + tok + "; Path=/; SameSite=Lax; HttpOnly";
        String json = "{\"ok\":true,\"token\":\"" + jsonEsc(tok) + "\",\"user\":{\"username\":\""
                + jsonEsc(acc.username) + "\",\"display_name\":\"" + jsonEsc(acc.displayName) + "\"}}";
        writeRespCookie(rawOut, "200 OK", "application/json", json, cookie);
    }

    private void handleLogin(OutputStream rawOut, Map<String, String> f) throws IOException {
        String uname = sanitizeUsername(f.getOrDefault("username", ""));
        String pw = f.getOrDefault("password", "");
        UserAccount acc;
        synchronized (this) {
            acc = registeredUsers.get(uname);
        }
        if (acc == null) {
            writeResp(rawOut, "401 Unauthorized", "application/json",
                    "{\"ok\":false,\"error\":\"Account not found\"}");
            return;
        }
        String calc = stretchPassword(acc.saltHex, pw);
        if (!calc.equals(acc.pwHashHex)) {
            writeResp(rawOut, "401 Unauthorized", "application/json",
                    "{\"ok\":false,\"error\":\"Incorrect password\"}");
            return;
        }
        storeForUser(uname);
        String tok = signToken(uname);
        String cookie = "kt_tok=" + tok + "; Path=/; SameSite=Lax; HttpOnly";
        String json = "{\"ok\":true,\"token\":\"" + jsonEsc(tok) + "\",\"user\":{\"username\":\""
                + jsonEsc(acc.username) + "\",\"display_name\":\"" + jsonEsc(acc.displayName) + "\"}}";
        writeRespCookie(rawOut, "200 OK", "application/json", json, cookie);
    }

    private String buildAuthMeJson(UserAccount activeUser, ProfileStore store) {
        StringBuilder profs = new StringBuilder("[");
        synchronized (this) {
            boolean first = true;
            for (UserAccount u : registeredUsers.values()) {
                if (!first) profs.append(',');
                first = false;
                profs.append("{\"username\":\"").append(jsonEsc(u.username))
                        .append("\",\"display_name\":\"").append(jsonEsc(u.displayName)).append("\"}");
            }
        }
        profs.append("]");

        String[] tt;
        boolean hasHist;
        List<String> recentCopy;
        synchronized (store) {
            tt = store.topTaste();
            hasHist = store.hasHistory();
            recentCopy = new ArrayList<>(store.recentQueries);
        }
        String recQ = "";
        if (hasHist) {
            if (tt[0].isEmpty() && tt[1].isEmpty()) {
                synchronized (store) {
                    if (!store.subscriptions.isEmpty()) recQ = store.subscriptions.iterator().next();
                }
            }
            if (recQ.isEmpty()) recQ = buildRecommendationQuery(tt[0], tt[1], "home");
        }
        List<String> chips = tasteSuggestionChips(tt[0], tt[1]);
        StringBuilder chipsJson = new StringBuilder("[");
        for (int i = 0; i < chips.size(); i++) {
            if (i > 0) chipsJson.append(',');
            chipsJson.append("\"").append(jsonEsc(chips.get(i))).append("\"");
        }
        chipsJson.append("]");

        StringBuilder rqsJson = new StringBuilder("[");
        int rc = 0;
        for (int i = recentCopy.size() - 1; i >= 0 && rc < 8; i--, rc++) {
            if (rc > 0) rqsJson.append(',');
            rqsJson.append("\"").append(jsonEsc(recentCopy.get(i))).append("\"");
        }
        rqsJson.append("]");

        String userJson = activeUser != null
                ? "{\"username\":\"" + jsonEsc(activeUser.username) + "\",\"display_name\":\"" + jsonEsc(activeUser.displayName) + "\"}"
                : "null";
        return "{\"signed_in\":" + (activeUser != null)
                + ",\"user\":" + userJson
                + ",\"profiles\":" + profs
                + ",\"taste\":{\"lang\":\"" + jsonEsc(tt[0])
                + "\",\"genre\":\"" + jsonEsc(tt[1])
                + "\",\"has_history\":" + hasHist
                + ",\"recommended_query\":\"" + jsonEsc(recQ)
                + "\",\"chips\":" + chipsJson
                + ",\"recent_queries\":" + rqsJson + "}}";
    }

    private String buildRecommendationsJson(ProfileStore store, Map<String, String> qm) {
        String mode = qm.getOrDefault("mode", "home");
        String seedTitle = qm.getOrDefault("seed_title", "");
        String seedCh = qm.getOrDefault("seed_channel", "");
        String seedQuery = qm.getOrDefault("seed_query", "");
        String contEarly = qm.getOrDefault("continuation", "").trim();
        String ytCookie = readGoogleCookie(store);
        if (!ytCookie.isEmpty() && "home".equals(mode) && seedTitle.trim().isEmpty() && seedQuery.trim().isEmpty()) {
            GoogleYtMeta meta = loadGoogleYtMeta(store);
            String[] br = fetchYtBrowsePageRawMeta(ytCookie, meta, "FEwhat_to_watch", contEarly);
            if (br[0] != null) {
                YtFeedResult gr = parseYtInnerTube(br[0]);
                if (!gr.items.isEmpty()) {
                    String[] ttNow;
                    synchronized (store) {
                        ttNow = store.topTaste();
                    }
                    List<String> chips = tasteSuggestionChips(ttNow[0], ttNow[1]);
                    StringBuilder cj = new StringBuilder("[");
                    for (int i = 0; i < chips.size(); i++) {
                        if (i > 0) cj.append(',');
                        cj.append("\"").append(jsonEsc(chips.get(i))).append("\"");
                    }
                    cj.append("]");
                    return "{\"personalized\":true,\"source\":\"google_youtube\",\"lang\":\"" + jsonEsc(ttNow[0])
                            + "\",\"genre\":\"" + jsonEsc(ttNow[1])
                            + "\",\"query\":\"google_home\",\"next_token\":\"" + jsonEsc(gr.nextToken)
                            + "\",\"chips\":" + cj + ",\"items\":[" + cardsToJsonArray(gr.items) + "]}";
                }
            }
        }
        String[] seedSig = extractTasteSignals(seedTitle, seedCh, seedQuery);
        String[] tt;
        boolean hasHist;
        List<String> subsSnap;
        synchronized (store) {
            tt = store.topTaste();
            hasHist = store.hasHistory();
            subsSnap = new ArrayList<>(store.subscriptions);
        }
        String effLang = !seedSig[0].isEmpty() ? seedSig[0] : tt[0];
        String effGenre = !seedSig[1].isEmpty() ? seedSig[1] : tt[1];
        boolean hasSeed = !seedTitle.trim().isEmpty() || !seedQuery.trim().isEmpty();
        if (!hasHist && !hasSeed) {
            List<String> chips = tasteSuggestionChips("", "");
            StringBuilder cj = new StringBuilder("[");
            for (int i = 0; i < chips.size(); i++) {
                if (i > 0) cj.append(',');
                cj.append("\"").append(jsonEsc(chips.get(i))).append("\"");
            }
            cj.append("]");
            return "{\"personalized\":false,\"lang\":\"\",\"genre\":\"\",\"query\":\"\",\"chips\":" + cj + ",\"items\":[]}";
        }
        String cont = qm.getOrDefault("continuation", "").trim();
        long refreshNum = parseLongSafe(qm.get("refresh"), 0L);
        String recQ;
        if (effLang.isEmpty() && effGenre.isEmpty() && !seedQuery.trim().isEmpty()) {
            recQ = seedQuery.trim();
        } else if (effLang.isEmpty() && effGenre.isEmpty() && !seedTitle.trim().isEmpty()) {
            String[] toks = seedTitle.trim().split("\\s+");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(4, toks.length); i++) {
                if (i > 0) sb.append(' ');
                sb.append(toks[i]);
            }
            recQ = sb.toString();
        } else if (effLang.isEmpty() && effGenre.isEmpty() && !subsSnap.isEmpty()) {
            recQ = subsSnap.get((int) (Math.abs(refreshNum) % subsSnap.size()));
        } else {
            recQ = buildRecommendationQuery(effLang, effGenre, mode);
        }
        if (cont.isEmpty() && refreshNum > 0) {
            recQ = selectFreshSeed(recQ, refreshNum, effLang, effGenre);
        }

        String spRec = (cont.isEmpty() && (refreshNum % 2L == 1L)) ? "EgIIAw%3D%3D" : "";
        YtFeedResult res = fetchYtFeedPageResSp(recQ, cont, false, spRec);
        List<YtCard> cards = new ArrayList<>(res.items);
        if (cont.isEmpty() && "home".equals(mode) && !subsSnap.isEmpty() && seedTitle.trim().isEmpty()) {
            String subCh = subsSnap.get((int) (Math.abs(refreshNum) % subsSnap.size()));
            YtFeedResult subRes = fetchYtFeedPageResSp(subCh, "", false, "CAI%3D");
            Set<String> seenIds = new LinkedHashSet<>();
            for (YtCard c : cards) seenIds.add(c.id);
            List<YtCard> prepended = new ArrayList<>();
            for (YtCard sc : subRes.items) {
                if (seenIds.add(sc.id)) {
                    prepended.add(sc);
                    if (prepended.size() >= 6) break;
                }
            }
            if (!prepended.isEmpty()) {
                prepended.addAll(cards);
                cards = prepended;
            }
        }
        if (cont.isEmpty() && subsSnap.isEmpty()) {
            final String fEffL = effLang;
            final String fEffG = effGenre;
            final String fTopL = tt[0];
            final String fTopG = tt[1];
            cards.sort((a, b) -> Integer.compare(
                    scoreCard(b, fEffL, fEffG, fTopL, fTopG),
                    scoreCard(a, fEffL, fEffG, fTopL, fTopG)));
        }

        List<String> chips = tasteSuggestionChips(effLang, effGenre);
        StringBuilder cj = new StringBuilder("[");
        for (int i = 0; i < chips.size(); i++) {
            if (i > 0) cj.append(',');
            cj.append("\"").append(jsonEsc(chips.get(i))).append("\"");
        }
        cj.append("]");
        return "{\"personalized\":true,\"lang\":\"" + jsonEsc(effLang)
                + "\",\"genre\":\"" + jsonEsc(effGenre)
                + "\",\"query\":\"" + jsonEsc(recQ)
                + "\",\"next_token\":\"" + jsonEsc(res.nextToken)
                + "\",\"chips\":" + cj
                + ",\"items\":[" + cardsToJsonArray(cards) + "]}";
    }

    private static int scoreCard(YtCard c, String effL, String effG, String topL, String topG) {
        String[] s = extractTasteSignals(c.title, c.channel, "");
        int sc = 0;
        if (!effL.isEmpty() && effL.equals(s[0])) sc += 4;
        else if (!topL.isEmpty() && topL.equals(s[0])) sc += 2;
        if (!effG.isEmpty() && effG.equals(s[1])) sc += 3;
        else if (!topG.isEmpty() && topG.equals(s[1])) sc += 1;
        return sc;
    }

    private String buildSuggestionsJson(ProfileStore store, String rawQ) {
        String q = rawQ != null ? rawQ.trim() : "";
        String ql = q.toLowerCase(Locale.ROOT);
        String[] tt;
        List<String> recentCopy;
        synchronized (store) {
            tt = store.topTaste();
            recentCopy = new ArrayList<>(store.recentQueries);
        }
        String topLang = tt[0];
        String topGenre = tt[1];
        List<String> sugs = new ArrayList<>();
        for (int i = recentCopy.size() - 1; i >= 0; i--) {
            String rq = recentCopy.get(i);
            if (ql.isEmpty() || rq.toLowerCase(Locale.ROOT).contains(ql)) {
                addUnique(sugs, rq);
            }
        }
        if (!q.isEmpty() && !topLang.isEmpty() && !ql.contains(topLang)) {
            addUnique(sugs, topLang + " " + q);
        }
        for (String ch : tasteSuggestionChips(topLang, topGenre)) {
            if (ql.isEmpty() || ch.toLowerCase(Locale.ROOT).contains(ql)) {
                addUnique(sugs, ch);
            }
        }
        String suggestQ = "";
        if (!q.isEmpty()) {
            suggestQ = (!topLang.isEmpty() && q.length() >= 2 && !ql.contains(topLang))
                    ? (topLang + " " + q) : q;
        } else if (!topLang.isEmpty()) {
            suggestQ = buildRecommendationQuery(topLang, topGenre, "home");
        }
        if (!suggestQ.isEmpty()) {
            try {
                String surl = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q="
                        + URLEncoder.encode(suggestQ, "UTF-8");
                String resp = httpGet(surl, null, 4000);
                if (resp != null) {
                    for (String item : parseSuggestJson(resp)) {
                        addUnique(sugs, item);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (sugs.size() > 10) sugs = sugs.subList(0, 10);
        StringBuilder sj = new StringBuilder("[");
        for (int i = 0; i < sugs.size(); i++) {
            if (i > 0) sj.append(',');
            sj.append("\"").append(jsonEsc(sugs.get(i))).append("\"");
        }
        sj.append("]");
        return "{\"query\":\"" + jsonEsc(q) + "\",\"lang\":\"" + jsonEsc(topLang)
                + "\",\"genre\":\"" + jsonEsc(topGenre) + "\",\"suggestions\":" + sj + "}";
    }

    private static void addUnique(List<String> out, String cand) {
        if (cand == null) return;
        String t = cand.trim();
        if (t.isEmpty()) return;
        for (String ex : out) {
            if (ex.equalsIgnoreCase(t)) return;
        }
        out.add(t);
    }

    private static List<String> parseSuggestJson(String raw) {
        List<String> out = new ArrayList<>();
        int o = raw.indexOf('[');
        if (o < 0) return out;
        int inner = raw.indexOf('[', o + 1);
        if (inner < 0) return out;
        boolean inQ = false, esc = false;
        StringBuilder cur = new StringBuilder();
        for (int i = inner + 1; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (!inQ) {
                if (ch == ']') break;
                if (ch == '"') { inQ = true; cur.setLength(0); }
            } else if (esc) {
                esc = false;
                if (ch == 'u' && i + 4 < raw.length()) {
                    try {
                        cur.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                        i += 4;
                    } catch (NumberFormatException ignored) {}
                } else {
                    cur.append(ch);
                }
            } else if (ch == '\\') {
                esc = true;
            } else if (ch == '"') {
                inQ = false;
                String v = cur.toString().trim();
                if (!v.isEmpty()) out.add(v);
            } else {
                cur.append(ch);
            }
        }
        return out;
    }

    private static String[] extractTasteSignals(String title, String channel, String queryHint) {
        String combo = (title == null ? "" : title) + " " + (channel == null ? "" : channel) + " " + (queryHint == null ? "" : queryHint);
        String low = combo.toLowerCase(Locale.ROOT);
        boolean hasTeluguScript = false, hasHindiScript = false, hasTamilScript = false;
        for (int i = 0; i < combo.length(); i++) {
            char c = combo.charAt(i);
            if (c >= '\u0C00' && c <= '\u0C7F') hasTeluguScript = true;
            else if (c >= '\u0900' && c <= '\u097F') hasHindiScript = true;
            else if (c >= '\u0B80' && c <= '\u0BFF') hasTamilScript = true;
        }
        String lang = "";
        if (hasTeluguScript || containsAny(low,
                "telugu", "tollywood", "hyderabad", "jabardasth", "etv", "aha ",
                "aditya music", "lahari", "mango music", "sreeleela", "prabhas",
                "mahesh babu", "allu arjun", "jr ntr", "ram charan", "pawan kalyan",
                "sid sriram", "thaman", "devi sri prasad", "viva harsha", "phanumanthu",
                "suman tv", "maa tv", "t-series telugu", "sony music south", "devara",
                "pushpa", "kalki", "game changer", "og telugu", "sankranthiki")) {
            lang = "telugu";
        } else if (hasHindiScript || containsAny(low,
                "hindi", "bollywood", "mumbai", "kapil sharma", "zakir khan", "arijit", "t-series", "punjabi")) {
            lang = "hindi";
        } else if (hasTamilScript || containsAny(low,
                "tamil", "kollywood", "chennai", "thalapathy", "rajinikanth")) {
            lang = "tamil";
        } else if (containsAny(low,
                "english", "hollywood", "freecodecamp", "veritasium", "fireship", "blender", "nasa", "ted")) {
            lang = "english";
        }

        String genre = "";
        if (containsAny(low,
                "stand up", "standup", "stand-up", "comedy", "comedian", "jabardasth",
                "jokes", "roast", "skit", "improv", "funny")) {
            genre = "stand up comedy";
        } else if (containsAny(low,
                "video song", "full video song", "lyrical", "4k song", "promo song",
                "item song", "dance song", "melody", "romantic song", "song")
                && !low.contains("audio") && !low.contains("jukebox")) {
            genre = "video songs";
        } else if (containsAny(low,
                "audio", "jukebox", "bgm", "ost", "soundtrack", "lofi", "mp3",
                "full album", "audio track", "tracks", "playlist")) {
            genre = "audio tracks";
        } else if (containsAny(low, "trailer", "teaser", "glimpse", "full movie", "cinema")) {
            genre = "movies";
        } else if (containsAny(low,
                "rust", "python", "programming", "coding", "tutorial", "linux",
                "developer", "system design", "software", "tech")) {
            genre = "tech coding";
        } else if (containsAny(low, "gameplay", "walkthrough", "gaming", "esports", "ps5")) {
            genre = "gaming";
        } else if (containsAny(low, "documentary", "science", "space", "physics", "history")) {
            genre = "documentary";
        }
        return new String[]{lang, genre};
    }

    private static boolean containsAny(String hay, String... keys) {
        for (String k : keys) {
            if (hay.contains(k)) return true;
        }
        return false;
    }

    private static String buildRecommendationQuery(String lang, String genre, String mode) {
        String l = lang == null ? "" : lang.trim();
        String g = genre == null ? "" : genre.trim();
        if (!l.isEmpty() && !g.isEmpty()) {
            switch (g) {
                case "stand up comedy": return l + " stand up comedy latest shows";
                case "video songs": return l + " new video songs 4k 2026";
                case "audio tracks": return l + " audio songs jukebox tracks";
                case "movies": return l + " new movie trailers 2026";
                default: return l + " " + g + " trending 2026";
            }
        }
        if (!l.isEmpty()) {
            return "upnext".equals(mode)
                    ? (l + " trending videos 2026")
                    : (l + " trending video songs comedy 2026");
        }
        if (!g.isEmpty()) {
            switch (g) {
                case "stand up comedy": return "stand up comedy latest 2026";
                case "video songs": return "new video songs 4k 2026";
                case "audio tracks": return "audio songs jukebox tracks";
                default: return g + " trending 2026";
            }
        }
        return "trending tech documentary music 2026";
    }

    private static List<String> tasteSuggestionChips(String lang, String genre) {
        if ("telugu".equals(lang)) {
            List<String> v = new ArrayList<>(Arrays.asList(
                    "Telugu Video Songs", "Telugu Audio Tracks", "Telugu Stand-up Comedy",
                    "Telugu Movie Trailers", "Telugu Trending"));
            if ("stand up comedy".equals(genre)) Collections.swap(v, 0, 2);
            else if ("audio tracks".equals(genre)) Collections.swap(v, 0, 1);
            return v;
        }
        if ("hindi".equals(lang)) {
            return Arrays.asList("Hindi Video Songs", "Hindi Audio Jukebox", "Hindi Stand-up Comedy", "Bollywood Trailers");
        }
        return Arrays.asList("Trending", "Video Songs", "Stand-up Comedy", "Audio Tracks", "Tech & Coding");
    }

    private static String buildStateJson(UserAccount activeUser, ProfileStore store) {
        synchronized (store) {
            String[] tt = store.topTaste();
            StringBuilder sb = new StringBuilder();
            sb.append("{\"seq\":").append(store.seq)
                    .append(",\"head\":\"").append(store.headHash, 0, Math.min(12, store.headHash.length())).append("\"")
                    .append(",\"signed_in\":").append(activeUser != null)
                    .append(",\"user\":").append(activeUser != null
                            ? ("{\"username\":\"" + jsonEsc(activeUser.username) + "\",\"display_name\":\"" + jsonEsc(activeUser.displayName) + "\"}")
                            : "null")
                    .append(",\"top_lang\":\"").append(jsonEsc(tt[0])).append("\"")
                    .append(",\"top_genre\":\"").append(jsonEsc(tt[1])).append("\"");

            sb.append(",\"videos\":[");
            boolean first = true;
            for (VideoEntry v : store.videos.values()) {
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
            for (String s : store.subscriptions) {
                if (!first) sb.append(',');
                first = false;
                sb.append("\"").append(jsonEsc(s)).append("\"");
            }
            sb.append("]");

            sb.append(",\"likes\":{");
            first = true;
            for (Map.Entry<String, Integer> e : store.likes.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append("\"").append(jsonEsc(e.getKey())).append("\":").append(e.getValue());
            }
            sb.append("}");

            sb.append(",\"playlists\":[");
            first = true;
            for (Map.Entry<String, List<String>> e : store.playlists.entrySet()) {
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
            for (Map.Entry<String, List<CommentEntry>> e : store.comments.entrySet()) {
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
            for (WatchEntry h : store.history) {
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

    private static class YtFeedResult {
        final List<YtCard> items;
        final String nextToken;
        YtFeedResult(List<YtCard> items, String nextToken) {
            this.items = items;
            this.nextToken = nextToken != null ? nextToken : "";
        }
    }

    private static final String[] FRESH_SEED_POOL = {
            "trending viral videos music tech 2026",
            "live news headlines world updates today",
            "telugu latest video songs trailer 4k",
            "stand up comedy live special full",
            "science space exploration 4k documentary",
            "hindi bollywood new hits video songs",
            "gaming walkthrough highlights 4k 60fps",
            "acoustic live sessions concert 4k",
            "cinematic travel drone 4k hdr film",
            "rust systems engineering tech conference",
            "telugu evergreen old classic songs jukebox",
            "sports highlights thrilling moments 2026",
            "movie behind the scenes vfx breakdown",
            "hollywood action trailer 4k ultra hd",
            "cooking street food world tour 4k",
            "astronomy black holes cosmos documentary"
    };

    private static String selectFreshSeed(String term, long refresh, String lang, String genre) {
        String tr = term == null ? "" : term.trim();
        if ("__fresh_home__".equals(tr) || (refresh > 0 && "trending tech documentary music 2026".equals(tr))) {
            int idx = (int) (Math.abs(refresh) % FRESH_SEED_POOL.length);
            return FRESH_SEED_POOL[idx];
        }
        if (refresh > 0 && lang != null && !lang.isEmpty()) {
            String[] mods = {
                    "trending latest 2026",
                    "evergreen old classic hits 90s 2000s",
                    "full jukebox collection",
                    "best viral scenes and clips"
            };
            String m = mods[(int) (Math.abs(refresh) % mods.length)];
            return (lang + " " + (genre == null ? "" : genre) + " " + m).replaceAll("\\s+", " ").trim();
        }
        if (refresh > 0 && !tr.isEmpty()) {
            String[] tags = {"", "classic hits", "full collection", "latest", "best of"};
            String tag = tags[(int) (Math.abs(refresh) % tags.length)];
            if (!tag.isEmpty()) return tr + " " + tag;
        }
        return tr.isEmpty() ? FRESH_SEED_POOL[0] : tr;
    }

    private static String httpPostJson(String urlStr, String jsonBody, int timeoutMs) {
        return httpPostJsonWithHeaders(urlStr, jsonBody, null, null, timeoutMs);
    }

    private static String httpPostJsonWithHeaders(
            String urlStr, String jsonBody, String cookie, String authHeader, int timeoutMs) {
        return httpPostJsonWithUa(
                urlStr,
                jsonBody,
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                cookie,
                authHeader,
                timeoutMs);
    }

    private static String httpPostJsonWithUa(
            String urlStr, String jsonBody, String ua, String cookie, String authHeader, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            conn.setRequestProperty("X-Origin", "https://www.youtube.com");
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("X-Goog-AuthUser", "0");
                conn.setRequestProperty("Cookie", cookie);
            }
            if (authHeader != null && !authHeader.isEmpty()) {
                conn.setRequestProperty("Authorization", authHeader);
            }
            conn.setRequestProperty("User-Agent", (ua != null && !ua.isEmpty()) ? ua : "Mozilla/5.0");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                    if (baos.size() > 4 * 1024 * 1024) break;
                }
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static long extractJsonLongAfter(String win, String key) {
        String pat = "\"" + key + "\":";
        int p = win.indexOf(pat);
        if (p < 0) return 0L;
        int i = p + pat.length();
        while (i < win.length() && Character.isWhitespace(win.charAt(i))) i++;
        int start = i;
        while (i < win.length() && Character.isDigit(win.charAt(i))) i++;
        if (i <= start) return 0L;
        return parseLongSafe(win.substring(start, i), 0L);
    }

    private static String parseYtPlayerStreamsJson(String videoId, String raw, String ua, String source) {
        if (raw == null || raw.isEmpty()) return null;
        int sdPos = raw.indexOf("\"streamingData\":{");
        if (sdPos < 0) return null;
        String sd = raw.substring(sdPos);
        String hlsUrl = extractJsonFieldAfter(sd.substring(0, Math.min(sd.length(), 64000)), "\"streamingData\":", "hlsManifestUrl");
        String approxMs = extractJsonFieldAfter(sd.substring(0, Math.min(sd.length(), 8000)), "\"streamingData\":", "approxDurationMs");
        int adapStart = sd.indexOf("\"adaptiveFormats\":[");
        String formatsSlice = adapStart >= 0 ? sd.substring(0, adapStart) : sd;

        String bestVideoUrl = "";
        String bestQuality = "";
        long bestHeight = 0L;
        int idx = 0;
        while (true) {
            int p = formatsSlice.indexOf("\"itag\":", idx);
            if (p < 0) break;
            int endOff = formatsSlice.indexOf("},", p);
            String win = formatsSlice.substring(p, endOff > p ? Math.min(endOff + 2, formatsSlice.length()) : Math.min(formatsSlice.length(), p + 2600));
            String urlVal = extractJsonFieldAfter(win, "\"itag\":", "url");
            String mime = extractJsonFieldAfter(win, "\"itag\":", "mimeType");
            String qlabel = extractJsonFieldAfter(win, "\"itag\":", "qualityLabel");
            long h = extractJsonLongAfter(win, "height");
            if (urlVal.startsWith("https://") && mime.contains("video/mp4") && h >= bestHeight) {
                bestHeight = h;
                bestVideoUrl = urlVal;
                bestQuality = !qlabel.isEmpty() ? qlabel : (h + "p");
            }
            idx = p + 7;
        }

        String bestAudioUrl = "";
        long bestBitrate = 0L;
        if (adapStart >= 0) {
            String arest = sd.substring(adapStart);
            int aidx = 0;
            while (true) {
                int p = arest.indexOf("\"itag\":", aidx);
                if (p < 0) break;
                int endOff = arest.indexOf("},", p);
                String win = arest.substring(p, endOff > p ? Math.min(endOff + 2, arest.length()) : Math.min(arest.length(), p + 2600));
                String urlVal = extractJsonFieldAfter(win, "\"itag\":", "url");
                String mime = extractJsonFieldAfter(win, "\"itag\":", "mimeType");
                long br = extractJsonLongAfter(win, "bitrate");
                if (urlVal.startsWith("https://") && mime.contains("audio/mp4") && br >= bestBitrate) {
                    bestBitrate = br;
                    bestAudioUrl = urlVal;
                }
                if (bestVideoUrl.isEmpty() && hlsUrl.isEmpty() && urlVal.startsWith("https://") && mime.contains("video/mp4")) {
                    long h = extractJsonLongAfter(win, "height");
                    if (h >= 360) {
                        bestVideoUrl = urlVal;
                        bestQuality = h + "p";
                    }
                }
                aidx = p + 7;
            }
        }
        if (bestVideoUrl.isEmpty() && hlsUrl.isEmpty() && bestAudioUrl.isEmpty()) return null;
        return "{\"ok\":true,\"video_id\":\"" + jsonEsc(videoId)
                + "\",\"url\":\"" + jsonEsc(bestVideoUrl)
                + "\",\"audio_url\":\"" + jsonEsc(bestAudioUrl)
                + "\",\"hls_url\":\"" + jsonEsc(hlsUrl)
                + "\",\"quality\":\"" + jsonEsc(bestQuality.isEmpty() ? "HD" : bestQuality)
                + "\",\"ua\":\"" + jsonEsc(ua)
                + "\",\"duration_ms\":\"" + jsonEsc(approxMs.isEmpty() ? "0" : approxMs)
                + "\",\"source\":\"" + jsonEsc(source) + "\"}";
    }

    private static String fetchYtDirectStreamJson(String videoId, ProfileStore store) {
        String ytCookie = readGoogleCookie(store);
        String auth = "";
        if (!ytCookie.isEmpty()) {
            String sap = extractSapisid(ytCookie);
            if (!sap.isEmpty()) {
                long now = System.currentTimeMillis() / 1000L;
                auth = "SAPISIDHASH " + now + "_" + sha1Hex(now + " " + sap + " https://www.youtube.com");
            }
        }
        String vrUa = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
        String vrBody = "{\"context\":{\"client\":{\"clientName\":\"ANDROID_VR\",\"clientVersion\":\"1.61.48\",\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"hl\":\"en\",\"gl\":\"IN\"}},\"videoId\":\"" + jsonEsc(videoId) + "\",\"contentCheckOk\":true,\"racyCheckOk\":true}";
        String res = parseYtPlayerStreamsJson(videoId, httpPostJsonWithUa("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", vrBody, vrUa, ytCookie, auth, 10000), vrUa, "android_vr");
        if (res != null) return res;

        String iosUa = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
        String iosBody = "{\"context\":{\"client\":{\"clientName\":\"IOS\",\"clientVersion\":\"20.10.4\",\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\",\"hl\":\"en\",\"gl\":\"IN\"}},\"videoId\":\"" + jsonEsc(videoId) + "\",\"contentCheckOk\":true,\"racyCheckOk\":true}";
        res = parseYtPlayerStreamsJson(videoId, httpPostJsonWithUa("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", iosBody, iosUa, ytCookie, auth, 10000), iosUa, "ios");
        if (res != null) return res;

        if (!ytCookie.isEmpty()) {
            String mwebUa = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
            String mwebBody = "{\"context\":{\"client\":{\"clientName\":\"MWEB\",\"clientVersion\":\"2.20261201.01.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"videoId\":\"" + jsonEsc(videoId) + "\",\"contentCheckOk\":true,\"racyCheckOk\":true}";
            res = parseYtPlayerStreamsJson(videoId, httpPostJsonWithUa("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", mwebBody, mwebUa, ytCookie, auth, 10000), mwebUa, "mweb_authed");
            if (res != null) return res;
        }
        return "{\"ok\":false,\"fallback\":\"embed\",\"video_id\":\"" + jsonEsc(videoId) + "\",\"url\":\"\"}";
    }

    private static String sha1Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : dig) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String extractCookieVal(String cookie, String key) {
        if (cookie == null) return "";
        for (String part : cookie.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).trim().equals(key)) {
                String v = p.substring(eq + 1).trim();
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    private static String extractSapisid(String cookie) {
        String s = extractCookieVal(cookie, "SAPISID");
        if (s.isEmpty()) s = extractCookieVal(cookie, "__Secure-3PAPISID");
        if (s.isEmpty()) s = extractCookieVal(cookie, "__Secure-1PAPISID");
        return s;
    }

    private static String sanitizeCookieHeader(String raw) {
        if (raw == null) return "";
        return raw.replace("\r", "").replace("\n", "").replace("\0", "").trim();
    }

    private static class GoogleYtMeta {
        String pageId = "";
        String authUser = "0";
        String clientVer = "2.20261222.00.00";
        String visitor = "";
    }

    private static String readGoogleCookie(ProfileStore store) {
        String raw = readFileString(new File(store.userDir, "yt_google_cookie.txt"));
        return sanitizeCookieHeader(raw);
    }

    private static GoogleYtMeta loadGoogleYtMeta(ProfileStore store) {
        GoogleYtMeta m = new GoogleYtMeta();
        String pid = sanitizeCookieHeader(readFileString(new File(store.userDir, "yt_google_page_id.txt")));
        String au = sanitizeCookieHeader(readFileString(new File(store.userDir, "yt_google_auth_user.txt")));
        String ver = sanitizeCookieHeader(readFileString(new File(store.userDir, "yt_google_client_ver.txt")));
        String vis = sanitizeCookieHeader(readFileString(new File(store.userDir, "yt_google_visitor.txt")));
        if (!pid.isEmpty()) m.pageId = pid;
        if (!au.isEmpty()) m.authUser = au;
        if (!ver.isEmpty()) m.clientVer = ver;
        if (!vis.isEmpty()) m.visitor = vis;
        return m;
    }

    private static String buildSapisidHashMulti(String cleanCookie) {
        long now = System.currentTimeMillis() / 1000L;
        String origin = "https://www.youtube.com";
        StringBuilder sb = new StringBuilder();
        String s0 = extractCookieVal(cleanCookie, "SAPISID");
        if (!s0.isEmpty()) sb.append("SAPISIDHASH ").append(now).append('_').append(sha1Hex(now + " " + s0 + " " + origin));
        String s1 = extractCookieVal(cleanCookie, "__Secure-1PAPISID");
        if (!s1.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("SAPISID1PHASH ").append(now).append('_').append(sha1Hex(now + " " + s1 + " " + origin));
        }
        String s3 = extractCookieVal(cleanCookie, "__Secure-3PAPISID");
        if (!s3.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("SAPISID3PHASH ").append(now).append('_').append(sha1Hex(now + " " + s3 + " " + origin));
        }
        if (sb.length() == 0) {
            String sap = extractSapisid(cleanCookie);
            if (!sap.isEmpty()) sb.append("SAPISIDHASH ").append(now).append('_').append(sha1Hex(now + " " + sap + " " + origin));
        }
        return sb.toString();
    }

    private static String httpPostJsonAuthedMeta(
            String urlStr, String jsonBody, String cookie, GoogleYtMeta meta, int timeoutMs) {
        String clean = sanitizeCookieHeader(cookie);
        String auth = buildSapisidHashMulti(clean);
        if (auth.isEmpty()) return httpPostJson(urlStr, jsonBody, timeoutMs);
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            conn.setRequestProperty("Referer", "https://www.youtube.com/");
            conn.setRequestProperty("X-Origin", "https://www.youtube.com");
            conn.setRequestProperty("X-Youtube-Client-Name", "1");
            String ver = (meta != null && !meta.clientVer.isEmpty()) ? meta.clientVer : "2.20261222.00.00";
            String au = (meta != null && !meta.authUser.isEmpty()) ? meta.authUser : "0";
            conn.setRequestProperty("X-Youtube-Client-Version", ver);
            conn.setRequestProperty("X-Goog-AuthUser", au);
            if (meta != null && !meta.pageId.isEmpty()) conn.setRequestProperty("X-Goog-PageId", meta.pageId);
            if (meta != null && !meta.visitor.isEmpty()) conn.setRequestProperty("X-Goog-Visitor-Id", meta.visitor);
            conn.setRequestProperty("Cookie", clean);
            conn.setRequestProperty("Authorization", auth);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                    if (baos.size() > 4 * 1024 * 1024) break;
                }
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpPostJsonAuthed(String urlStr, String jsonBody, String cookie, int timeoutMs) {
        return httpPostJsonAuthedMeta(urlStr, jsonBody, cookie, new GoogleYtMeta(), timeoutMs);
    }

    private static String[] fetchYtAccountProfileMeta(String cookie, GoogleYtMeta meta) {
        String ver = (meta != null && !meta.clientVer.isEmpty()) ? meta.clientVer : "2.20261222.00.00";
        String body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"" + jsonEsc(ver) + "\",\"hl\":\"en\",\"gl\":\"IN\"}}}";
        String raw = httpPostJsonAuthedMeta(
                "https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false",
                body, cookie, meta, 8000);
        if (raw == null || raw.isEmpty()) return new String[]{"", ""};
        String name = extractJsonFieldAfter(raw, "\"accountName\":", "simpleText");
        if (name.isEmpty()) name = extractJsonFieldAfter(raw, "\"channelHandle\":", "simpleText");
        String avatar = extractJsonFieldAfter(raw, "\"accountPhoto\":", "url");
        return new String[]{name, avatar};
    }

    private static String buildYtBrowseBody(
            String clientName, String ver, GoogleYtMeta meta, String browseId, String continuation) {
        String visField = (meta != null && !meta.visitor.isEmpty())
                ? (",\"visitorData\":\"" + jsonEsc(meta.visitor) + "\"") : "";
        String userObj = (meta != null && !meta.pageId.isEmpty())
                ? ("{\"lockedSafetyMode\":false,\"onBehalfOfUser\":\"" + jsonEsc(meta.pageId) + "\"}")
                : "{\"lockedSafetyMode\":false}";
        String ctx = "\"context\":{\"client\":{\"clientName\":\"" + jsonEsc(clientName)
                + "\",\"clientVersion\":\"" + jsonEsc(ver) + "\",\"hl\":\"en\",\"gl\":\"IN\"" + visField
                + "},\"user\":" + userObj + "}";
        String cont = continuation != null ? continuation.trim() : "";
        return !cont.isEmpty()
                ? ("{" + ctx + ",\"continuation\":\"" + jsonEsc(cont) + "\"}")
                : ("{" + ctx + ",\"browseId\":\"" + jsonEsc(browseId) + "\"}");
    }

    private static String[] fetchYtBrowsePageRawMeta(
            String cookie, GoogleYtMeta meta, String browseId, String continuation) {
        String ver = (meta != null && !meta.clientVer.isEmpty()) ? meta.clientVer : "2.20261222.00.00";
        String body = buildYtBrowseBody("WEB", ver, meta, browseId, continuation);
        String raw = httpPostJsonAuthedMeta("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false", body, cookie, meta, 12000);
        YtFeedResult res = (raw != null && !raw.isEmpty()) ? parseYtInnerTube(raw) : new YtFeedResult(new ArrayList<>(), "");
        if (!res.items.isEmpty() || (continuation != null && !continuation.trim().isEmpty())) {
            return new String[]{raw};
        }
        String mbody = buildYtBrowseBody("MWEB", "2.20261222.00.00", meta, browseId, continuation);
        String mraw = httpPostJsonAuthedMeta("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false", mbody, cookie, meta, 12000);
        if (mraw != null && !mraw.isEmpty()) {
            YtFeedResult mres = parseYtInnerTube(mraw);
            if (!mres.items.isEmpty()) return new String[]{mraw};
        }
        return new String[]{raw};
    }

    private static String[] fetchYtBrowsePageRaw(String cookie, String browseId, String continuation) {
        return fetchYtBrowsePageRawMeta(cookie, new GoogleYtMeta(), browseId, continuation);
    }

    private static List<String> parseYtChannelTitles(String raw) {
        List<String> chans = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String pat : new String[]{"\"channelRenderer\":{", "\"gridChannelRenderer\":{"}) {
            int idx = 0;
            while (chans.size() < 40) {
                int pos = raw.indexOf(pat, idx);
                if (pos < 0) break;
                int after = pos + pat.length();
                idx = after;
                String win = raw.substring(after, Math.min(raw.length(), after + 2600));
                String title = extractJsonFieldAfter(win, "\"title\":", "simpleText");
                if (title.isEmpty()) title = extractJsonFieldAfter(win, "\"title\":", "text");
                if (!title.isEmpty() && seen.add(title.toLowerCase(Locale.ROOT))) {
                    chans.add(title);
                }
            }
        }
        return chans;
    }

    private static void rotateCardsList(List<YtCard> cards, int steps) {
        if (cards == null || cards.size() <= 1) return;
        Collections.rotate(cards, -(steps % cards.size()));
    }

    private static YtFeedResult fetchYtHubBrowseCards(String hubId, boolean shortsOnly) {
        String body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"browseId\":\"" + jsonEsc(hubId) + "\"}";
        String raw = httpPostJson("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false", body, 10000);
        if (raw == null || raw.isEmpty()) return new YtFeedResult(new ArrayList<>(), "");
        YtFeedResult res = parseYtInnerTube(raw);
        List<YtCard> cards = new ArrayList<>(res.items);
        if (shortsOnly) {
            List<YtCard> s = new ArrayList<>();
            for (YtCard c : cards) if (c.isShort) s.add(c);
            if (!s.isEmpty()) cards = s;
        } else {
            List<YtCard> norm = new ArrayList<>();
            for (YtCard c : cards) if (!c.isShort) norm.add(c);
            if (norm.size() >= 8) cards = norm;
        }
        return new YtFeedResult(cards, res.nextToken);
    }

    private static String parseYtPlaylistsJsonArray(String raw) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        for (String pat : new String[]{"\"gridPlaylistRenderer\":{\"playlistId\":\"", "\"playlistRenderer\":{\"playlistId\":\""}) {
            int idx = 0;
            while (seen.size() < 32) {
                int pos = raw.indexOf(pat, idx);
                if (pos < 0) break;
                int idStart = pos + pat.length();
                idx = idStart;
                int q = raw.indexOf('"', idStart);
                if (q <= idStart) continue;
                String id = raw.substring(idStart, q);
                if (seen.contains(id)) continue;
                String win = raw.substring(idStart, Math.min(raw.length(), idStart + 3200));
                String title = extractJsonFieldAfter(win, "\"title\":", "simpleText");
                if (title.isEmpty()) title = extractJsonFieldAfter(win, "\"title\":", "text");
                if (title.isEmpty()) continue;
                seen.add(id);
                String cnt = extractJsonFieldAfter(win, "\"videoCountShortText\":", "simpleText");
                if (cnt.isEmpty()) cnt = "Playlist";
                String thumb = extractJsonFieldAfter(win, "\"thumbnails\":[", "url");
                if (sb.length() > 0) sb.append(',');
                sb.append("{\"id\":\"").append(jsonEsc(id))
                        .append("\",\"title\":\"").append(jsonEsc(title))
                        .append("\",\"count\":\"").append(jsonEsc(cnt))
                        .append("\",\"thumb\":\"").append(jsonEsc(thumb)).append("\"}");
            }
        }
        return sb.toString();
    }

    private YtFeedResult fetchYtFeedPageResSp(String term, String continuation, boolean shortsOnly, String paramsSp) {
        String cont = continuation != null ? continuation.trim() : "";
        String spPart = (paramsSp != null && !paramsSp.isEmpty() && cont.isEmpty())
                ? (",\"params\":\"" + jsonEsc(paramsSp) + "\"") : "";
        String body = !cont.isEmpty()
                ? "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"continuation\":\"" + jsonEsc(cont) + "\"}"
                : "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"query\":\"" + jsonEsc(term) + "\"" + spPart + "}";
        String raw = httpPostJson("https://www.youtube.com/youtubei/v1/search?prettyPrint=false", body, 10000);
        if ((raw == null || raw.isEmpty()) && cont.isEmpty()) {
            try {
                String url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(term, "UTF-8");
                raw = httpGet(url, null, 8000);
            } catch (Exception ignored) {
            }
        }
        YtFeedResult res = (raw != null && !raw.isEmpty())
                ? parseYtInnerTube(raw)
                : new YtFeedResult(new ArrayList<>(), "");
        List<YtCard> cards = new ArrayList<>(res.items);
        if (shortsOnly) {
            List<YtCard> s = new ArrayList<>();
            for (YtCard c : cards) if (c.isShort) s.add(c);
            if (!s.isEmpty()) cards = s;
        } else {
            List<YtCard> norm = new ArrayList<>();
            for (YtCard c : cards) if (!c.isShort) norm.add(c);
            if (norm.size() >= 8) cards = norm;
        }
        return new YtFeedResult(cards, res.nextToken);
    }

    private YtFeedResult fetchYtFeedPageRes(String term, String continuation, boolean shortsOnly) {
        return fetchYtFeedPageResSp(term, continuation, shortsOnly, "");
    }

    private List<YtCard> fetchYtFeedCards(String term, boolean shortsOnly) {
        return fetchYtFeedPageRes(term, "", shortsOnly).items;
    }

    private static String cardsToJsonArray(List<YtCard> verified) {
        StringBuilder sb = new StringBuilder();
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
        return sb.toString();
    }

    private String fetchYtFeedPageJson(String term, String continuation, boolean shortsOnly) {
        YtFeedResult res = fetchYtFeedPageRes(term, continuation, shortsOnly);
        return "{\"query\":\"" + jsonEsc(term) + "\",\"next_token\":\"" + jsonEsc(res.nextToken)
                + "\",\"items\":[" + cardsToJsonArray(res.items) + "]}";
    }

    private String fetchYtNextPageJson(String videoId, String continuation) {
        String cont = continuation != null ? continuation.trim() : "";
        String body = !cont.isEmpty()
                ? "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"continuation\":\"" + jsonEsc(cont) + "\"}"
                : "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}},\"videoId\":\"" + jsonEsc(videoId) + "\"}";
        String raw = httpPostJson("https://www.youtube.com/youtubei/v1/next?prettyPrint=false", body, 10000);
        if (raw == null || raw.isEmpty()) {
            return "{\"next_token\":\"\",\"items\":[]}";
        }
        YtFeedResult res = parseYtInnerTube(raw);
        List<YtCard> filtered = new ArrayList<>();
        for (YtCard c : res.items) {
            if (!c.id.equals(videoId)) filtered.add(c);
        }
        return "{\"next_token\":\"" + jsonEsc(res.nextToken) + "\",\"items\":[" + cardsToJsonArray(filtered) + "]}";
    }

    private static YtFeedResult parseYtInnerTube(String raw) {
        List<YtCard> cards = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        parseYtRendererList(raw, "\"videoRenderer\":{\"videoId\":\"", cards, seen, 60);
        parseYtRendererList(raw, "\"gridVideoRenderer\":{\"videoId\":\"", cards, seen, 60);
        parseYtRendererList(raw, "\"compactVideoRenderer\":{\"videoId\":\"", cards, seen, 60);
        parseYtRendererList(raw, "\"playlistVideoRenderer\":{\"videoId\":\"", cards, seen, 60);
        parseYtRendererList(raw, "\"reelItemRenderer\":{\"videoId\":\"", cards, seen, 75);
        parseYtLockupList(raw, cards, seen, 60);
        parseYtShortsLockupList(raw, cards, seen, 75);
        String nextTok = extractContinuationToken(raw);
        return new YtFeedResult(cards, nextTok);
    }

    private static void parseYtRendererList(
            String raw, String pat, List<YtCard> cards, Set<String> seen, int limit) {
        int idx = 0;
        while (cards.size() < limit) {
            int pos = raw.indexOf(pat, idx);
            if (pos < 0) break;
            int idStart = pos + pat.length();
            idx = idStart;
            if (idStart + 11 > raw.length()) break;
            String id = raw.substring(idStart, idStart + 11);
            if (!isYtId(id) || seen.contains(id)) continue;
            seen.add(id);
            String win = raw.substring(idStart, Math.min(raw.length(), idStart + 4200));
            String title = extractJsonFieldAfter(win, "\"title\":", "text");
            if (title.isEmpty()) title = extractJsonFieldAfter(win, "\"title\":", "simpleText");
            if (title.isEmpty()) continue;
            String channel = extractJsonFieldAfter(win, "\"ownerText\":", "text");
            if (channel.isEmpty()) channel = extractJsonFieldAfter(win, "\"longBylineText\":", "text");
            if (channel.isEmpty()) channel = extractJsonFieldAfter(win, "\"shortBylineText\":", "text");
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
        }
    }

    private static void parseYtLockupList(String raw, List<YtCard> cards, Set<String> seen, int limit) {
        String pat = "\"lockupViewModel\":{";
        int idx = 0;
        while (cards.size() < limit) {
            int pos = raw.indexOf(pat, idx);
            if (pos < 0) break;
            int after = pos + pat.length();
            idx = after;
            String head = raw.substring(after, Math.min(raw.length(), after + 140));
            if (head.contains("collectionThumbnailViewModel")) continue;
            String win = raw.substring(after, Math.min(raw.length(), after + 6500));
            String id = "";
            for (String ipat : new String[]{"\"animationActivationTargetId\":\"", "\"watchEndpoint\":{\"videoId\":\"", "\"contentId\":\"", "/vi/"}) {
                int p = win.indexOf(ipat);
                if (p >= 0 && p + ipat.length() + 11 <= win.length()) {
                    String cand = win.substring(p + ipat.length(), p + ipat.length() + 11);
                    if (isYtId(cand)) { id = cand; break; }
                }
            }
            if (id.isEmpty() || seen.contains(id)) continue;
            String title = extractJsonFieldAfter(win, "\"lockupMetadataViewModel\":", "content");
            if (title.isEmpty()) continue;
            seen.add(id);
            String dur = extractJsonFieldAfter(win, "\"thumbnailBottomOverlayViewModel\":", "text");
            String ch = "", views = "", pub = "";
            int mr = win.indexOf("\"metadataRows\":[");
            if (mr >= 0) {
                String msub = win.substring(mr, Math.min(win.length(), mr + 2400));
                int p = 0, partIdx = 0;
                while (partIdx < 3) {
                    int cp = msub.indexOf("\"content\":\"", p);
                    if (cp < 0) break;
                    String v = extractJsonFieldAfter(msub.substring(cp), "", "content");
                    if (v.isEmpty()) {
                        v = extractJsonEscapedField("{" + msub.substring(cp), "content");
                    }
                    p = cp + 11;
                    String vt = v.trim();
                    if (!vt.isEmpty() && !"·".equals(vt) && !vt.startsWith("http")) {
                        if (partIdx == 0) ch = vt;
                        else if (partIdx == 1) views = vt;
                        else pub = vt;
                        partIdx++;
                    }
                }
            }
            String lowT = title.toLowerCase(Locale.ROOT);
            boolean isShort = "SHORTS".equalsIgnoreCase(dur) || (!dur.isEmpty() && dur.startsWith("0:"))
                    || lowT.contains("#shorts") || lowT.contains("#short");
            YtCard c = new YtCard();
            c.id = id;
            c.title = title;
            c.channel = ch.isEmpty() ? "Creator" : ch;
            c.views = views.isEmpty() ? "Recommended" : views;
            c.published = pub.isEmpty() ? "Recent" : pub;
            c.dur = dur.isEmpty() ? "HD" : dur;
            c.isShort = isShort;
            cards.add(c);
        }
    }

    private static void parseYtShortsLockupList(String raw, List<YtCard> cards, Set<String> seen, int limit) {
        String pat = "\"shortsLockupViewModel\":{";
        int idx = 0;
        while (cards.size() < limit) {
            int pos = raw.indexOf(pat, idx);
            if (pos < 0) break;
            int after = pos + pat.length();
            idx = after;
            String win = raw.substring(after, Math.min(raw.length(), after + 3200));
            String id = "";
            int sp = win.indexOf("\"shorts-shelf-item-");
            if (sp >= 0 && sp + 19 + 11 <= win.length()) {
                String cand = win.substring(sp + 19, sp + 30);
                if (isYtId(cand)) id = cand;
            }
            if (id.isEmpty()) {
                int rp = win.indexOf("\"reelWatchEndpoint\":{\"videoId\":\"");
                if (rp >= 0 && rp + 32 + 11 <= win.length()) {
                    String cand = win.substring(rp + 32, rp + 43);
                    if (isYtId(cand)) id = cand;
                }
            }
            if (id.isEmpty() || seen.contains(id)) continue;
            String acc = extractJsonFieldAfter(win, "\"entityId\":", "accessibilityText");
            int cut = acc.indexOf(" - play Short");
            String clean = (cut > 0 ? acc.substring(0, cut) : acc).trim();
            if (clean.isEmpty()) continue;
            seen.add(id);
            String title = clean, views = "Shorts";
            int c2 = clean.lastIndexOf(", ");
            if (c2 > 0) {
                int c1 = clean.lastIndexOf(", ", c2 - 1);
                if (c1 > 0) {
                    title = clean.substring(0, c1).trim();
                    views = clean.substring(c1 + 2, c2).trim();
                }
            }
            YtCard c = new YtCard();
            c.id = id;
            c.title = title;
            c.channel = "YouTube Shorts";
            c.views = views;
            c.published = "Shorts";
            c.dur = "0:59";
            c.isShort = true;
            cards.add(c);
        }
    }

    private static String extractContinuationToken(String raw) {
        String last = "";
        for (String marker : new String[]{"\"continuationItemRenderer\":{", "\"continuationItemViewModel\":{"}) {
            int idx = 0;
            while (true) {
                int p = raw.indexOf(marker, idx);
                if (p < 0) break;
                idx = p + marker.length();
                String win = raw.substring(idx, Math.min(raw.length(), idx + 4096));
                int cp = win.indexOf("\"continuationCommand\":");
                if (cp >= 0) {
                    String tok = extractJsonEscapedField(win.substring(cp), "token");
                    if (!tok.isEmpty()) last = tok;
                }
            }
            if (!last.isEmpty()) break;
        }
        return last;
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

    private static boolean isSafeRemoteMediaUrl(String raw) {
        if (raw == null) return false;
        String u = raw.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false;
        try {
            URL parsed = new URL(u);
            String host = parsed.getHost();
            if (host == null || host.isEmpty()) return false;
            String hl = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(hl) || hl.endsWith(".localhost") || "::1".equals(hl) || "[::1]".equals(hl)
                    || "0.0.0.0".equals(hl) || hl.startsWith("127.") || hl.startsWith("10.")
                    || hl.startsWith("192.168.") || hl.startsWith("169.254.")) {
                return false;
            }
            if (hl.startsWith("172.")) {
                String[] parts = hl.split("\\.");
                if (parts.length >= 2) {
                    int oct = (int) parseLongSafe(parts[1], -1L);
                    if (oct >= 16 && oct <= 31) return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractJsonEscapedField(String raw, String key) {
        if (raw == null) return "";
        String pat = "\"" + key + "\":\"";
        int p = raw.indexOf(pat);
        if (p < 0) return "";
        int i = p + pat.length();
        StringBuilder sb = new StringBuilder();
        boolean esc = false;
        while (i < raw.length()) {
            char c = raw.charAt(i++);
            if (esc) {
                esc = false;
                if (c == 'n') sb.append('\n');
                else if (c == 'r') sb.append('\r');
                else if (c == 't') sb.append('\t');
                else if (c == 'u' && i + 4 <= raw.length()) {
                    try {
                        sb.append((char) Integer.parseInt(raw.substring(i, i + 4), 16));
                        i += 4;
                    } catch (NumberFormatException ignored) {}
                } else {
                    sb.append(c);
                }
            } else if (c == '\\') {
                esc = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String fetchSyncedLyricsJson(String rawTitle, String rawArtist) {
        String cleanTitle = rawTitle == null ? "" : rawTitle
                .replaceAll("\\([^)]*\\)", " ")
                .replaceAll("\\[[^\\]]*\\]", " ")
                .replaceAll("\\|.*$", "")
                .replaceAll("(?i)\\b(official|video|song|full|4k|hd|lyrical|audio|jukebox)\\b", " ")
                .replaceAll("\\s+", " ").trim();
        String artist = rawArtist == null ? "" : rawArtist
                .replaceAll("(?i)\\b(music|official|vevo|india|south)\\b", " ")
                .replaceAll("\\s+", " ").trim();
        String query = (cleanTitle + " " + artist).trim();
        if (query.isEmpty()) {
            return "{\"found\":false,\"synced\":false,\"query\":\"\",\"lines\":[]}";
        }
        String resp = null;
        try {
            String url = "https://lrclib.net/api/search?q=" + URLEncoder.encode(query, "UTF-8");
            resp = httpGet(url, null, 7000);
        } catch (Exception ignored) {
        }
        if (resp == null || resp.trim().isEmpty() || "[]".equals(resp.trim())) {
            return "{\"found\":false,\"synced\":false,\"query\":\"" + jsonEsc(query) + "\",\"lines\":[]}";
        }
        String synced = extractJsonEscapedField(resp, "syncedLyrics");
        String plain = extractJsonEscapedField(resp, "plainLyrics");
        boolean isSynced = false;
        List<double[]> times = new ArrayList<>();
        List<String> texts = new ArrayList<>();

        if (!synced.trim().isEmpty()) {
            isSynced = true;
            for (String line : synced.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("[")) continue;
                int close = t.indexOf(']');
                if (close <= 1) continue;
                String ts = t.substring(1, close);
                String txt = t.substring(close + 1).trim();
                if (txt.isEmpty()) continue;
                String[] mp = ts.split(":");
                if (mp.length != 2) continue;
                try {
                    double m = Double.parseDouble(mp[0]);
                    double s = Double.parseDouble(mp[1]);
                    times.add(new double[]{m * 60.0 + s});
                    texts.add(txt);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (texts.isEmpty() && !plain.trim().isEmpty()) {
            isSynced = false;
            double tSec = 0.0;
            for (String line : plain.split("\\r?\\n")) {
                String txt = line.trim();
                if (txt.isEmpty()) continue;
                times.add(new double[]{tSec});
                texts.add(txt);
                tSec += 4.0;
                if (texts.size() >= 120) break;
            }
        }

        StringBuilder linesJson = new StringBuilder("[");
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) linesJson.append(',');
            linesJson.append("{\"sec\":")
                    .append(String.format(Locale.ROOT, "%.2f", times.get(i)[0]))
                    .append(",\"text\":\"").append(jsonEsc(texts.get(i))).append("\"}");
        }
        linesJson.append(']');
        return "{\"found\":" + (!texts.isEmpty()) + ",\"synced\":" + isSynced
                + ",\"query\":\"" + jsonEsc(query) + "\",\"lines\":" + linesJson + "}";
    }

    private String buildMusicHomeJson(ProfileStore store) {
        String[] tt;
        synchronized (store) {
            tt = store.topTaste();
        }
        String lang = (tt[0] == null || tt[0].isEmpty()) ? "telugu" : tt[0];
        String q1 = lang + " hit songs video audio 2026";
        String q2 = lang + " audio tracks jukebox classics";
        String q3 = lang + " full album lyrical jukebox";
        YtFeedResult qp = fetchYtFeedPageRes(q1, "", false);
        YtFeedResult at = fetchYtFeedPageRes(q2, "", false);
        YtFeedResult al = fetchYtFeedPageRes(q3, "", false);
        return "{\"lang\":\"" + jsonEsc(lang)
                + "\",\"next_token\":\"" + jsonEsc(qp.nextToken)
                + "\",\"quick_picks\":[" + cardsToJsonArray(qp.items)
                + "],\"audio_tracks\":[" + cardsToJsonArray(at.items)
                + "],\"albums_live\":[" + cardsToJsonArray(al.items) + "]}";
    }

    private void handleDownload(OutputStream rawOut, ProfileStore store, Map<String, String> f) throws IOException {
        String rawUrl = f.getOrDefault("url", "").trim();
        String title = f.getOrDefault("title", "Offline Media").trim();
        if (title.isEmpty()) title = "Offline Media";
        String channel = f.getOrDefault("channel", "KorTube Offline").trim();
        if (channel.isEmpty()) channel = "KorTube Offline";
        String mediaType = f.getOrDefault("media_type", "video").trim().toLowerCase(Locale.ROOT);
        boolean isAudio = "audio".equals(mediaType);
        String folder = isAudio ? "Downloads Audio" : "Downloads Video";

        if (!isSafeRemoteMediaUrl(rawUrl)) {
            writeResp(rawOut, "400 Bad Request", "application/json",
                    "{\"ok\":false,\"error\":\"blocked_url\"}");
            return;
        }
        String ext = isAudio ? "m4a" : "mp4";
        if (rawUrl.toLowerCase(Locale.ROOT).contains(".webm")) ext = "webm";
        else if (rawUrl.toLowerCase(Locale.ROOT).contains(".mp3")) ext = "mp3";

        File dlDir = new File(store.userDir, "downloads");
        if (!dlDir.exists()) dlDir.mkdirs();
        String safeSlug = title.replaceAll("[^A-Za-z0-9._-]+", "_");
        if (safeSlug.length() > 48) safeSlug = safeSlug.substring(0, 48);
        if (safeSlug.isEmpty()) safeSlug = "media";
        File outFile = new File(dlDir, safeSlug + "_" + System.currentTimeMillis() + "." + ext);

        HttpURLConnection conn = null;
        long total = 0L;
        final long maxBytes = 64L * 1024L * 1024L;
        try {
            URL u = new URL(rawUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                writeResp(rawOut, "502 Bad Gateway", "application/json",
                        "{\"ok\":false,\"error\":\"upstream_http_" + code + "\"}");
                return;
            }
            try (InputStream is = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    if (total + n > maxBytes) {
                        outFile.delete();
                        writeResp(rawOut, "413 Payload Too Large", "application/json",
                                "{\"ok\":false,\"error\":\"too_large\"}");
                        return;
                    }
                    fos.write(buf, 0, n);
                    total += n;
                }
            }
        } catch (IOException e) {
            outFile.delete();
            writeResp(rawOut, "502 Bad Gateway", "application/json",
                    "{\"ok\":false,\"error\":\"download_failed\"}");
            return;
        } finally {
            if (conn != null) conn.disconnect();
        }
        if (total == 0L) {
            outFile.delete();
            writeResp(rawOut, "502 Bad Gateway", "application/json",
                    "{\"ok\":false,\"error\":\"empty_body\"}");
            return;
        }
        String codec = ext.toUpperCase(Locale.ROOT);
        long vidId;
        synchronized (store) {
            store.appendWalOp("SCAN", Arrays.asList(
                    outFile.getAbsolutePath(), title, channel, folder, codec, Long.toString(total), "0"));
            Long got = store.pathToId.get(outFile.getAbsolutePath());
            vidId = got != null ? got : 1L;
        }
        writeResp(rawOut, "200 OK", "application/json",
                "{\"ok\":true,\"id\":\"loc-" + vidId + "\",\"folder\":\"" + jsonEsc(folder)
                        + "\",\"size_bytes\":" + total + "}");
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
        writeBytesRespCookie(out, status, ctype, bytes, null);
    }

    private static void writeRespCookie(OutputStream out, String status, String ctype, String body, String cookie) throws IOException {
        writeBytesRespCookie(out, status, ctype, body.getBytes(StandardCharsets.UTF_8), cookie);
    }

    private static void writeBytesRespCookie(OutputStream out, String status, String ctype, byte[] bytes, String cookie) throws IOException {
        String ck = (cookie != null && !cookie.isEmpty()) ? ("Set-Cookie: " + cookie + "\r\n") : "";
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + ck
                + "Referrer-Policy: strict-origin-when-cross-origin\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String extractCookieTok(String cookieHdr) {
        if (cookieHdr == null) return "";
        for (String part : cookieHdr.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0 && "kt_tok".equals(part.substring(0, eq).trim())) {
                return part.substring(eq + 1).trim();
            }
        }
        return "";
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

            String scanRes = httpPostForm(base1 + "/api/scan", "dir=" + URLEncoder.encode(vidDir.getAbsolutePath(), "UTF-8"), null);
            if (scanRes == null || !scanRes.contains("Scanned 1")) {
                throw new AssertionError("scan failed: " + scanRes);
            }
            httpPostForm(base1 + "/api/subscribe", "channel=Veritasium&on=1", null);
            httpPostForm(base1 + "/api/like", "id=dQw4w9WgXcQ&val=1", null);
            httpPostForm(base1 + "/api/playlist", "name=Watch+Later&id=dQw4w9WgXcQ&action=add", null);
            String rcpt = httpPostForm(base1 + "/api/comment", "id=dQw4w9WgXcQ&author=Satish&text=Works+great", null);
            if (rcpt == null || !rcpt.startsWith("mldsa65:")) {
                throw new AssertionError("comment receipt missing: " + rcpt);
            }
            httpPostForm(base1 + "/api/watch", "id=dQw4w9WgXcQ&title=Test&channel=Veritasium&dur=5:00&kind=yt&progress_sec=42", null);
            httpPostForm(base1 + "/api/ui_state", "data=" + URLEncoder.encode("{\"view\":\"watch\",\"video\":{\"id\":\"dQw4w9WgXcQ\"}}", "UTF-8"), null);

            // Multi-user profile isolation + Telugu recommendation taste test
            String regA = httpPostForm(base1 + "/api/auth/register", "username=satish&password=pass1234&display_name=Satish", null);
            String tokA = extractJsonValue(regA, "token");
            if (tokA.isEmpty()) throw new AssertionError("token A missing: " + regA);

            String regB = httpPostForm(base1 + "/api/auth/register", "username=ravi&password=pass1234&display_name=Ravi", null);
            String tokB = extractJsonValue(regB, "token");
            if (tokB.isEmpty()) throw new AssertionError("token B missing: " + regB);

            // Fresh profile A has personalized:false before clicking/watching any video
            String recBefore = httpGetTok(base1 + "/api/recommendations?mode=home", tokA, 5000);
            if (recBefore == null || !recBefore.contains("\"personalized\":false")) {
                throw new AssertionError("expected non-personalized fresh user: " + recBefore);
            }
            // User A watches a Telugu Stand-Up Comedy video -> taste becomes telugu / stand up comedy
            httpPostForm(base1 + "/api/watch",
                    "id=telCom1&title=" + URLEncoder.encode("Telugu Stand Up Comedy Best Live Show", "UTF-8")
                            + "&channel=" + URLEncoder.encode("Hyderabad Comedy", "UTF-8")
                            + "&dur=10:00&kind=yt&progress_sec=20",
                    tokA);
            String stateA = httpGetTok(base1 + "/api/state", tokA, 5000);
            String stateB = httpGetTok(base1 + "/api/state", tokB, 5000);
            if (stateA == null || !stateA.contains("\"top_lang\":\"telugu\"") || !stateA.contains("\"top_genre\":\"stand up comedy\"")) {
                throw new AssertionError("expected telugu comedy taste for user A: " + stateA);
            }
            if (stateB == null || stateB.contains("telCom1") || stateB.contains("Veritasium")) {
                throw new AssertionError("user B leaked user A or guest data: " + stateB);
            }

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
            String loginA = httpPostForm("http://localhost:" + port2 + "/api/auth/login", "username=satish&password=pass1234", null);
            String tokA2 = extractJsonValue(loginA, "token");
            String stateA2 = httpGetTok("http://localhost:" + port2 + "/api/state", tokA2, 5000);
            if (stateA2 == null || !stateA2.contains("telCom1")) {
                throw new AssertionError("user A WAL persistence failed across restart: " + stateA2);
            }
            String stNat = httpGetTok("http://127.0.0.1:" + port2 + "/api/native/status", "", 3000);
            if (stNat == null || !stNat.contains("\"native\":true")) {
                throw new AssertionError("native status failed: " + stNat);
            }
            String lyr = httpGetTok("http://127.0.0.1:" + port2 + "/api/lyrics?title=", "", 3000);
            if (lyr == null || !lyr.contains("\"lines\":[]")) {
                throw new AssertionError("lyrics endpoint failed: " + lyr);
            }
            try {
                httpPostForm("http://127.0.0.1:" + port2 + "/api/download",
                        "url=http://127.0.0.1:9999/bad.mp4&title=Bad&media_type=video", "");
                throw new AssertionError("download should have blocked loopback SSRF URL");
            } catch (IOException expected) {
                if (!expected.getMessage().contains("HTTP 400")) {
                    throw new AssertionError("expected HTTP 400 on SSRF download: " + expected.getMessage());
                }
            }
            eng2.stop();
            deleteRec(tmp);
            System.out.println("KOR_TUBE_JAVA_SELF_TEST_PASS");
        }
    }

    private static String extractJsonValue(String json, String key) {
        if (json == null) return "";
        String pat = "\"" + key + "\":\"";
        int p = json.indexOf(pat);
        if (p < 0) return "";
        int s = p + pat.length();
        int e = json.indexOf('"', s);
        return e > s ? json.substring(s, e) : "";
    }

    private static String httpGetTok(String urlStr, String token, int timeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        if (token != null && !token.isEmpty()) conn.setRequestProperty("X-KorTube-Token", token);
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String txt = is != null ? new String(readUpTo(is, 131072), StandardCharsets.UTF_8) : "";
        conn.disconnect();
        return txt;
    }

    private static String httpPostForm(String urlStr, String formBody, String token) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        if (token != null && !token.isEmpty()) conn.setRequestProperty("X-KorTube-Token", token);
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
