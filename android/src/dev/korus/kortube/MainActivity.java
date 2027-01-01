package dev.korus.kortube;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_MEDIA_VIDEO = 7901;

    private FrameLayout rootLayout;
    private WebView webView;
    private View customVideoView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private KorTubeEngine engine;
    private boolean usingNativeRust = false;
    private volatile boolean playingAudio = false;
    private int currentPort = 17900;
    private OnBackInvokedCallback backCallback;

    public class KtAndroidJsBridge {
        @android.webkit.JavascriptInterface
        public boolean isPipSupported() {
            return Build.VERSION.SDK_INT >= 26;
        }

        @android.webkit.JavascriptInterface
        public void setPlayingAudio(boolean playing) {
            playingAudio = playing;
        }

        @android.webkit.JavascriptInterface
        public void enterPip() {
            runOnUiThread(() -> enterAndroidPipMode());
        }
    }

    private void enterAndroidPipMode() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                android.app.PictureInPictureParams params =
                        new android.app.PictureInPictureParams.Builder()
                                .setAspectRatio(new android.util.Rational(16, 9))
                                .build();
                enterPictureInPictureMode(params);
            } catch (Throwable ignored) {}
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int bg = Color.parseColor("#070709");
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(bg);
        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            if (customVideoView != null || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode())) {
                v.setPadding(0, 0, 0, 0);
                return insets;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sb = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                v.setPadding(sb.left, sb.top, sb.right, sb.bottom);
            } else {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(rootLayout);
        rootLayout.requestApplyInsets();

        int nativePort = -1;
        if (NativeBridge.isNativeLoaded()) {
            try {
                nativePort = NativeBridge.nativeStartServer(
                        getFilesDir().getAbsolutePath(), "127.0.0.1:17900");
            } catch (Throwable ignored) {
                nativePort = -1;
            }
        }
        if (nativePort > 0) {
            usingNativeRust = true;
            currentPort = nativePort;
        } else {
            byte[] htmlBytes = loadAssetBytes("index.html");
            engine = new KorTubeEngine(getFilesDir(), htmlBytes, true);
            engine.setMediaScanHook(this::scanMediaStoreVideos);
            engine.setStreamOpener(this::openContentStream);
            try {
                currentPort = engine.start(17900);
            } catch (IOException e) {
                currentPort = 17900;
            }
        }

        setupWebView();
        ensureVideoPermissionAndScan();
        registerModernBackCallback();
    }

    private boolean isTvDevice() {
        try {
            android.app.UiModeManager um = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
            return um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void setupWebView() {
        WebView wv = new WebView(this);
        wv.setBackgroundColor(Color.parseColor("#070709"));
        wv.setFocusable(true);
        wv.setFocusableInTouchMode(true);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUserAgentString(s.getUserAgentString().replace("; wv)", ")"));
        wv.addJavascriptInterface(new KtAndroidJsBridge(), "KtAndroid");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame() && view != null) {
                    view.postDelayed(() -> {
                        if (webView != null) {
                            webView.loadUrl("http://localhost:" + currentPort + "/");
                        }
                    }, 400);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != null) {
                    rootLayout.removeView(view);
                    try { view.destroy(); } catch (Throwable ignored) {}
                }
                webView = null;
                setupWebView();
                return true;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customVideoView != null) {
                    if (callback != null) callback.onCustomViewHidden();
                    return;
                }
                customVideoView = view;
                customViewCallback = callback;
                if (webView != null) webView.setVisibility(View.GONE);
                rootLayout.addView(customVideoView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                rootLayout.requestApplyInsets();
            }

            @Override
            public void onHideCustomView() {
                exitCustomFullscreen();
            }
        });

        webView = wv;
        rootLayout.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        wv.requestFocus();
        wv.loadUrl("http://localhost:" + currentPort + (isTvDevice() ? "/?tv=1" : "/"));
    }

    private void exitCustomFullscreen() {
        if (customVideoView == null) return;
        rootLayout.removeView(customVideoView);
        customVideoView = null;
        if (customViewCallback != null) {
            try { customViewCallback.onCustomViewHidden(); } catch (Throwable ignored) {}
            customViewCallback = null;
        }
        if (webView != null) webView.setVisibility(View.VISIBLE);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        rootLayout.requestApplyInsets();
    }

    private void registerModernBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::handleBackNavigation;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackNavigation();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBackNavigation();
            return true;
        }
        if (webView != null) {
            String mediaAct = null;
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                mediaAct = "play_pause";
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
                mediaAct = "next";
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                mediaAct = "prev";
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                mediaAct = "ff";
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                mediaAct = "rw";
            }
            if (mediaAct != null) {
                webView.evaluateJavascript("window.__ktMediaKey&&window.__ktMediaKey('" + mediaAct + "')", null);
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void handleBackNavigation() {
        if (customVideoView != null) {
            exitCustomFullscreen();
            return;
        }
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript(
                "(function(){return window.__ktHandleBack?window.__ktHandleBack():false;})()",
                value -> {
                    if ("true".equals(value)) {
                        return;
                    }
                    if (webView != null && webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        finish();
                    }
                });
    }

    private void ensureVideoPermissionAndScan() {
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            new Thread(this::scanMediaStoreVideos, "kortube-scan").start();
        } else {
            requestPermissions(new String[]{perm}, REQ_MEDIA_VIDEO);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MEDIA_VIDEO && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            new Thread(this::scanMediaStoreVideos, "kortube-scan").start();
        }
    }

    private int scanMediaStoreVideos() {
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            return 0;
        }
        int added = 0;
        Set<String> nativeDirs = new LinkedHashSet<>();
        ContentResolver cr = getContentResolver();
        String[] proj = {
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.TITLE,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.MIME_TYPE,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATA
        };
        try (Cursor c = cr.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                proj,
                null,
                null,
                MediaStore.Video.Media.DATE_ADDED + " DESC"
        )) {
            if (c != null) {
                int iId = c.getColumnIndex(MediaStore.Video.Media._ID);
                int iTitle = c.getColumnIndex(MediaStore.Video.Media.TITLE);
                int iName = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME);
                int iBucket = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME);
                int iMime = c.getColumnIndex(MediaStore.Video.Media.MIME_TYPE);
                int iSize = c.getColumnIndex(MediaStore.Video.Media.SIZE);
                int iDur = c.getColumnIndex(MediaStore.Video.Media.DURATION);
                int iData = c.getColumnIndex(MediaStore.Video.Media.DATA);
                while (c.moveToNext() && added < 200) {
                    long vidId = iId >= 0 ? c.getLong(iId) : 0L;
                    if (vidId <= 0L) continue;
                    String dataPath = iData >= 0 ? c.getString(iData) : null;
                    if (usingNativeRust) {
                        if (dataPath != null && !dataPath.isEmpty()) {
                            File parent = new File(dataPath).getParentFile();
                            if (parent != null && parent.isDirectory() && parent.canRead()) {
                                nativeDirs.add(parent.getAbsolutePath());
                            }
                        }
                        continue;
                    }
                    if (engine == null) continue;
                    Uri itemUri = Uri.withAppendedPath(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Long.toString(vidId));
                    String title = iTitle >= 0 ? c.getString(iTitle) : null;
                    if (title == null || title.trim().isEmpty()) {
                        title = iName >= 0 ? c.getString(iName) : "Device Video";
                    }
                    String bucket = iBucket >= 0 ? c.getString(iBucket) : "Device";
                    String mime = iMime >= 0 ? c.getString(iMime) : "video/mp4";
                    String codec = mimeToCodec(mime);
                    long sz = iSize >= 0 ? c.getLong(iSize) : 0L;
                    long dur = iDur >= 0 ? c.getLong(iDur) : 0L;
                    engine.addMediaStoreVideo(
                            itemUri.toString(),
                            title,
                            bucket,
                            bucket,
                            codec,
                            sz,
                            dur);
                    added++;
                }
            }
        } catch (Throwable ignored) {
        }
        if (usingNativeRust && !nativeDirs.isEmpty()) {
            for (String d : nativeDirs) {
                if (postFormScan(d)) added++;
            }
        }
        return added;
    }

    private boolean postFormScan(String dirPath) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL("http://127.0.0.1:" + currentPort + "/api/scan");
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] payload = ("dir=" + URLEncoder.encode(dirPath, "UTF-8")).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            return conn.getResponseCode() == 200;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private KorTubeEngine.StreamData openContentStream(String uriStr) throws IOException {
        Uri uri = Uri.parse(uriStr);
        ContentResolver cr = getContentResolver();
        String mime = cr.getType(uri);
        AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r");
        if (afd != null) {
            long len = afd.getLength();
            FileInputStream fis = afd.createInputStream();
            return new KorTubeEngine.StreamData(fis, len, mime != null ? mime : "video/mp4", afd);
        }
        InputStream is = cr.openInputStream(uri);
        if (is == null) throw new IOException("Cannot open content URI");
        return new KorTubeEngine.StreamData(is, -1L, mime != null ? mime : "video/mp4", is);
    }

    private static String mimeToCodec(String mime) {
        if (mime == null) return "MP4";
        String low = mime.toLowerCase();
        if (low.contains("webm")) return "WEBM";
        if (low.contains("matroska")) return "MKV";
        if (low.contains("quicktime")) return "MOV";
        if (low.contains("ogg")) return "OGV";
        return "MP4";
    }

    private byte[] loadAssetBytes(String name) {
        try (InputStream is = getAssets().open(name)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) >= 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        } catch (IOException e) {
            return "<!doctype html><html><body>KorTube asset missing</body></html>"
                    .getBytes(StandardCharsets.UTF_8);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        boolean keepActive = playingAudio || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode());
        if (webView != null && !keepActive) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (playingAudio && Build.VERSION.SDK_INT >= 26) {
            enterAndroidPipMode();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        if (webView != null) {
            final String js = "window.__ktSetPipUi && window.__ktSetPipUi(" + isInPictureInPictureMode + ");";
            webView.post(() -> webView.evaluateJavascript(js, null));
        }
        if (rootLayout != null) {
            rootLayout.post(() -> rootLayout.requestApplyInsets());
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            } catch (Throwable ignored) {}
            backCallback = null;
        }
        if (webView != null) {
            try {
                rootLayout.removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        if (usingNativeRust) {
            try {
                NativeBridge.nativeStopServer(currentPort);
            } catch (Throwable ignored) {}
        }
        if (engine != null) {
            engine.stop();
            engine = null;
        }
        super.onDestroy();
    }
}
