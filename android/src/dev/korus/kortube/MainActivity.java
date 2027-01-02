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
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.net.http.SslError;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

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
    private FrameLayout googleLoginContainer;
    private WebView googleLoginWebView;
    private NativePlayerView nativePlayerView;

    private KorTubeEngine engine;
    private boolean usingNativeRust = false;
    private volatile boolean playingAudio = false;
    private volatile boolean appFullscreen = false;
    private volatile boolean googleAuthDelivered = false;
    private int currentPort = 17900;
    private OnBackInvokedCallback backCallback;

    private boolean pinchTracking = false;
    private float pinchStartSpan = 0f;
    private float pinchLastReportedSpan = 0f;
    private float pinchLastScale = 1f;

    public class KtAndroidJsBridge {
        @android.webkit.JavascriptInterface
        public boolean isPipSupported() {
            return Build.VERSION.SDK_INT >= 26;
        }

        @android.webkit.JavascriptInterface
        public void setPlayingAudio(boolean playing) {
            playingAudio = playing;
            runOnUiThread(() -> updateKeepScreenOnFlag());
        }

        @android.webkit.JavascriptInterface
        public void setFullscreen(boolean on) {
            runOnUiThread(() -> setAppFullscreen(on));
        }

        @android.webkit.JavascriptInterface
        public boolean isFullscreen() {
            return appFullscreen || customVideoView != null;
        }

        @android.webkit.JavascriptInterface
        public void setScreenBrightness(float level) {
            final float clamped = Math.max(0.05f, Math.min(1.0f, level));
            runOnUiThread(() -> {
                try {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = clamped;
                    getWindow().setAttributes(lp);
                } catch (Throwable ignored) {}
            });
        }

        @android.webkit.JavascriptInterface
        public float getScreenBrightness() {
            try {
                float b = getWindow().getAttributes().screenBrightness;
                return b > 0f ? b : 0.65f;
            } catch (Throwable ignored) {
                return 0.65f;
            }
        }

        @android.webkit.JavascriptInterface
        public int adjustVolume(int deltaPct) {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am == null) return 50;
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max <= 0) return 50;
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int curPct = Math.round((cur * 100f) / max);
                int nextPct = Math.max(0, Math.min(100, curPct + deltaPct));
                int nextIdx = Math.round((nextPct * max) / 100f);
                if (nextIdx == cur && deltaPct != 0) {
                    nextIdx = Math.max(0, Math.min(max, cur + (deltaPct > 0 ? 1 : -1)));
                    nextPct = Math.round((nextIdx * 100f) / max);
                }
                am.setStreamVolume(AudioManager.STREAM_MUSIC, nextIdx, 0);
                return nextPct;
            } catch (Throwable ignored) {
                return 50;
            }
        }

        @android.webkit.JavascriptInterface
        public int getVolumePct() {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am == null) return 50;
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max <= 0) return 50;
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                return Math.round((cur * 100f) / max);
            } catch (Throwable ignored) {
                return 50;
            }
        }

        @android.webkit.JavascriptInterface
        public boolean isNativeStreamSupported() {
            return true;
        }

        @android.webkit.JavascriptInterface
        public void playNativeStream(String url, String ua, float speed, int startSec) {
            runOnUiThread(() -> {
                ensureNativePlayerView();
                playingAudio = true;
                updateKeepScreenOnFlag();
                nativePlayerView.startStream(url, ua, speed, startSec);
            });
        }

        @android.webkit.JavascriptInterface
        public void stopNativeStream() {
            runOnUiThread(() -> {
                if (nativePlayerView != null) {
                    nativePlayerView.stop();
                    nativePlayerView.setVisibility(View.GONE);
                }
                playingAudio = false;
                updateKeepScreenOnFlag();
            });
        }

        @android.webkit.JavascriptInterface
        public void setNativeBounds(float leftCss, float topCss, float wCss, float hCss, boolean visible, boolean fs, boolean mini) {
            runOnUiThread(() -> {
                if (nativePlayerView == null) return;
                boolean inPip = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode();
                if (!visible && !inPip && !fs) {
                    nativePlayerView.setVisibility(View.GONE);
                    return;
                }
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) nativePlayerView.getLayoutParams();
                if (fs || inPip) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.leftMargin = 0;
                    lp.topMargin = 0;
                } else {
                    float d = getResources().getDisplayMetrics().density;
                    lp.width = Math.max(1, Math.round(wCss * d));
                    lp.height = Math.max(1, Math.round(hCss * d));
                    lp.leftMargin = Math.round(leftCss * d);
                    lp.topMargin = Math.round(topCss * d);
                }
                nativePlayerView.setLayoutParams(lp);
                nativePlayerView.setFullscreenState(fs);
                nativePlayerView.setMiniMode(mini || inPip);
                nativePlayerView.setVisibility(View.VISIBLE);
                if (googleLoginContainer != null) {
                    googleLoginContainer.bringToFront();
                }
            });
        }

        @android.webkit.JavascriptInterface
        public void seekNativeSec(int sec) {
            runOnUiThread(() -> {
                if (nativePlayerView != null) nativePlayerView.seekToSec(sec);
            });
        }

        @android.webkit.JavascriptInterface
        public void toggleNativePlay(boolean play) {
            runOnUiThread(() -> {
                if (nativePlayerView != null) nativePlayerView.setPlaying(play);
            });
        }

        @android.webkit.JavascriptInterface
        public void setNativeSpeed(float spd) {
            runOnUiThread(() -> {
                if (nativePlayerView != null) nativePlayerView.setPlaybackSpeed(spd);
            });
        }

        @android.webkit.JavascriptInterface
        public void setNativeZoomFill(boolean fill) {
            runOnUiThread(() -> {
                if (nativePlayerView != null) nativePlayerView.setZoomToFill(fill);
            });
        }

        @android.webkit.JavascriptInterface
        public void openGoogleSignIn() {
            runOnUiThread(() -> showGoogleSignInOverlay());
        }

        @android.webkit.JavascriptInterface
        public void signOutGoogle() {
            runOnUiThread(() -> {
                try {
                    CookieManager.getInstance().removeAllCookies(null);
                    CookieManager.getInstance().flush();
                } catch (Throwable ignored) {}
            });
        }

        @android.webkit.JavascriptInterface
        public void enterPip() {
            runOnUiThread(() -> enterAndroidPipMode());
        }
    }

    private void ensureNativePlayerView() {
        if (nativePlayerView != null) return;
        nativePlayerView = new NativePlayerView(this, new NativePlayerView.Listener() {
            @Override
            public void onPlaybackState(boolean playing, int posSec, int durSec) {
                playingAudio = playing;
                updateKeepScreenOnFlag();
                if (webView != null) {
                    final String js = String.format(java.util.Locale.US,
                            "window.__ktOnNativeState&&window.__ktOnNativeState(%s,%d,%d);",
                            playing ? "true" : "false", posSec, durSec);
                    webView.post(() -> {
                        if (webView != null) webView.evaluateJavascript(js, null);
                    });
                }
            }

            @Override
            public void onCompleted() {
                if (webView != null) {
                    webView.post(() -> {
                        if (webView != null) webView.evaluateJavascript("window.__ktOnNativeComplete&&window.__ktOnNativeComplete();", null);
                    });
                }
            }

            @Override
            public void onErrorFallback(String reason) {
                playingAudio = false;
                updateKeepScreenOnFlag();
                if (nativePlayerView != null) {
                    nativePlayerView.setVisibility(View.GONE);
                }
                if (webView != null) {
                    final String qReason = JSONObject.quote(reason != null ? reason : "error");
                    webView.post(() -> {
                        if (webView != null) webView.evaluateJavascript("window.__ktOnNativeFallback&&window.__ktOnNativeFallback(" + qReason + ");", null);
                    });
                }
            }

            @Override
            public void onToggleFullscreen(boolean fs) {
                setAppFullscreen(fs);
                if (webView != null) {
                    final String js = "window.__ktSetFullscreenUi&&window.__ktSetFullscreenUi(" + (fs ? "true" : "false") + ");";
                    webView.post(() -> {
                        if (webView != null) webView.evaluateJavascript(js, null);
                    });
                }
            }

            @Override
            public void onMinimizeToMini() {
                if (webView != null) {
                    webView.post(() -> {
                        if (webView != null) webView.evaluateJavascript("window.__ktOnNativeMinimize&&window.__ktOnNativeMinimize();", null);
                    });
                }
            }

            @Override
            public float getBrightness() {
                try {
                    float b = getWindow().getAttributes().screenBrightness;
                    return b > 0f ? b : 0.65f;
                } catch (Throwable ignored) {
                    return 0.65f;
                }
            }

            @Override
            public void setBrightness(float level) {
                try {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = Math.max(0.05f, Math.min(1.0f, level));
                    getWindow().setAttributes(lp);
                } catch (Throwable ignored) {}
            }

            @Override
            public int adjustVolume(int deltaPct) {
                try {
                    AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (am == null) return 50;
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (max <= 0) return 50;
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int curPct = Math.round((cur * 100f) / max);
                    int nextPct = Math.max(0, Math.min(100, curPct + deltaPct));
                    int nextIdx = Math.round((nextPct * max) / 100f);
                    if (nextIdx == cur && deltaPct != 0) {
                        nextIdx = Math.max(0, Math.min(max, cur + (deltaPct > 0 ? 1 : -1)));
                        nextPct = Math.round((nextIdx * 100f) / max);
                    }
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, nextIdx, 0);
                    return nextPct;
                } catch (Throwable ignored) {
                    return 50;
                }
            }
        });
        nativePlayerView.setVisibility(View.GONE);
        rootLayout.addView(nativePlayerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (googleLoginContainer != null) {
            googleLoginContainer.bringToFront();
        }
    }

    private void updateKeepScreenOnFlag() {
        boolean nativeActive = nativePlayerView != null && nativePlayerView.isPlayingNow();
        boolean keepOn = playingAudio || nativeActive || appFullscreen || customVideoView != null;
        try {
            if (keepOn) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            if (webView != null) {
                webView.setKeepScreenOn(keepOn);
            }
            if (nativePlayerView != null) {
                nativePlayerView.setKeepScreenOn(keepOn);
            }
        } catch (Throwable ignored) {}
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
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            } catch (Throwable ignored) {}
        }

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(bg);
        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            if (customVideoView != null || appFullscreen || (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode())) {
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
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                updateKeepScreenOnFlag();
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

    private void setAppFullscreen(boolean on) {
        appFullscreen = on;
        if (on) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
        updateKeepScreenOnFlag();
        if (nativePlayerView != null) {
            nativePlayerView.setFullscreenState(on);
        }
        if (rootLayout != null) {
            rootLayout.requestApplyInsets();
        }
    }

    private void showGoogleSignInOverlay() {
        closeGoogleSignInOverlay();
        googleAuthDelivered = false;

        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(Color.parseColor("#070709"));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#111116"));
        int pad = Math.round(12 * getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad / 2, pad, pad / 2);

        TextView title = new TextView(this);
        title.setText("Sign in with Google • accounts.google.com");
        title.setTextColor(Color.WHITE);
        title.setTextSize(14f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, tlp);

        Button retryBtn = new Button(this);
        retryBtn.setText("Retry");
        retryBtn.setTextColor(Color.WHITE);
        retryBtn.setBackgroundColor(Color.parseColor("#24242c"));
        bar.addView(retryBtn);

        Button syncBtn = new Button(this);
        syncBtn.setText("Sync Now");
        syncBtn.setTextColor(Color.WHITE);
        syncBtn.setBackgroundColor(Color.parseColor("#1f5e3b"));
        bar.addView(syncBtn);

        Button closeBtn = new Button(this);
        closeBtn.setText("Cancel");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setBackgroundColor(Color.parseColor("#a30016"));
        closeBtn.setOnClickListener(v -> closeGoogleSignInOverlay());
        bar.addView(closeBtn);

        TextView statusNotice = new TextView(this);
        statusNotice.setText("Sign in with Google. Once YouTube loads, your Home feed, Subscriptions, Playlists & History sync automatically (or tap Sync Now).");
        statusNotice.setTextColor(Color.parseColor("#d4d4dc"));
        statusNotice.setBackgroundColor(Color.parseColor("#0c0c10"));
        statusNotice.setTextSize(12f);
        statusNotice.setPadding(pad, pad / 3, pad, pad / 3);

        WebView lwv = new WebView(this);
        lwv.setBackgroundColor(Color.parseColor("#070709"));
        WebSettings ls = lwv.getSettings();
        ls.setJavaScriptEnabled(true);
        ls.setDomStorageEnabled(true);
        ls.setDatabaseEnabled(true);
        ls.setAllowFileAccess(false);
        ls.setAllowContentAccess(false);
        ls.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ls.setGeolocationEnabled(false);
        ls.setUseWideViewPort(true);
        ls.setLoadWithOverviewMode(true);
        ls.setUserAgentString(ls.getUserAgentString().replace("; wv)", ")"));

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(lwv, true);

        final String startUrl = "https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fwww.youtube.com%2F";
        retryBtn.setOnClickListener(v -> {
            clearTransientLoginWebViewState();
            lwv.loadUrl(startUrl);
        });

        final Runnable attemptCapture = () -> {
            if (googleAuthDelivered || googleLoginWebView != lwv) return;
            try {
                CookieManager cmi = CookieManager.getInstance();
                cmi.flush();
                String merged = mergeCookieStrings(
                        cmi.getCookie("https://www.youtube.com"),
                        cmi.getCookie("https://m.youtube.com"),
                        cmi.getCookie("https://music.youtube.com"));
                if (!hasSapisidSession(merged)) {
                    statusNotice.setText("Finish Google sign-in on youtube.com first, then tap Sync Now.");
                    return;
                }
                googleAuthDelivered = true;
                lwv.evaluateJavascript(
                        "(function(){try{var c=window.ytcfg;"
                                + "return JSON.stringify({"
                                + "page_id:(c&&c.get?String(c.get('DELEGATED_SESSION_ID')||''):''),"
                                + "auth_user:(c&&c.get&&c.get('SESSION_INDEX')!=null?String(c.get('SESSION_INDEX')):'0'),"
                                + "client_version:(c&&c.get?String(c.get('INNERTUBE_CLIENT_VERSION')||''):''),"
                                + "visitor_data:(c&&c.get?String(c.get('VISITOR_DATA')||''):'')"
                                + "});}catch(e){return '{}';}})()",
                        metaRaw -> {
                            String pageId = "", authUser = "0", clientVer = "", visitor = "";
                            try {
                                String cleaned = metaRaw != null ? metaRaw.trim() : "{}";
                                if (cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
                                    cleaned = new JSONObject("{\"s\":" + cleaned + "}").getString("s");
                                }
                                JSONObject mj = new JSONObject(cleaned);
                                pageId = mj.optString("page_id", "");
                                authUser = mj.optString("auth_user", "0");
                                clientVer = mj.optString("client_version", "");
                                visitor = mj.optString("visitor_data", "");
                            } catch (Throwable ignored) {}
                            JSONObject outObj = new JSONObject();
                            try {
                                outObj.put("cookie", merged);
                                outObj.put("page_id", pageId);
                                outObj.put("auth_user", authUser);
                                outObj.put("client_version", clientVer);
                                outObj.put("visitor_data", visitor);
                            } catch (Throwable ignored) {}
                            final String payload = JSONObject.quote(outObj.toString());
                            runOnUiThread(() -> {
                                closeGoogleSignInOverlay();
                                if (webView != null) {
                                    webView.evaluateJavascript(
                                            "window.__ktOnGoogleCookieCaptured && window.__ktOnGoogleCookieCaptured(" + payload + ");",
                                            null);
                                }
                            });
                        });
            } catch (Throwable ignored) {}
        };
        syncBtn.setOnClickListener(v -> attemptCapture.run());

        lwv.setWebViewClient(new WebViewClient() {
            private boolean isTrustedGoogleHost(Uri u) {
                if (u == null || !"https".equalsIgnoreCase(u.getScheme())) return false;
                String h = u.getHost();
                if (h == null || h.isEmpty()) return false;
                h = h.toLowerCase(java.util.Locale.ROOT);
                String[] base = {"google.com", "youtube.com", "gstatic.com", "googleusercontent.com"};
                for (String b : base) {
                    if (h.equals(b) || h.endsWith("." + b)) return true;
                }
                return h.matches("(.+\\.)?google\\.((com|co)\\.)?[a-z]{2}");
            }

            private boolean mayFillMainFrame(Uri u) {
                if (!isTrustedGoogleHost(u)) return false;
                String h = u.getHost().toLowerCase(java.util.Locale.ROOT);
                String[] untrusted = {"googleusercontent.com", "sites.google.com", "script.google.com", "docs.google.com"};
                for (String bad : untrusted) {
                    if (h.equals(bad) || h.endsWith("." + bad)) return false;
                }
                return true;
            }

            private boolean isYoutubeFinalHost(Uri u) {
                if (u == null || u.getHost() == null) return false;
                String h = u.getHost().toLowerCase(java.util.Locale.ROOT);
                return "www.youtube.com".equals(h) || "m.youtube.com".equals(h) || "music.youtube.com".equals(h);
            }

            private void inspectCookies(String url, boolean finished) {
                if (googleAuthDelivered || url == null) return;
                Uri u = Uri.parse(url);
                if (u.getHost() != null) {
                    title.setText("Sign in with Google • " + u.getHost());
                }
                String path = u.getPath() != null ? u.getPath() : "";
                if (path.contains("/rejected") || url.contains("disallowed_useragent")) {
                    statusNotice.setText("Google blocked embedded sign-in on this WebView. Use 'Paste YouTube Cookie' in Sign-In settings or tap Retry.");
                    return;
                }
                if (isYoutubeFinalHost(u) && finished) {
                    String merged = mergeCookieStrings(
                            CookieManager.getInstance().getCookie("https://www.youtube.com"),
                            CookieManager.getInstance().getCookie("https://m.youtube.com"),
                            CookieManager.getInstance().getCookie("https://music.youtube.com"));
                    if (hasSapisidSession(merged)) {
                        statusNotice.setText("Google session detected! Syncing your YouTube Home, Subscriptions & Playlists...");
                        lwv.postDelayed(attemptCapture, 750);
                    }
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                if (req == null || req.getUrl() == null) return true;
                boolean allow = req.isForMainFrame()
                        ? mayFillMainFrame(req.getUrl())
                        : (isTrustedGoogleHost(req.getUrl()) || "about".equalsIgnoreCase(req.getUrl().getScheme()));
                if (!allow && req.isForMainFrame()) {
                    statusNotice.setText("Blocked non-Google navigation: " + req.getUrl().getHost());
                }
                return !allow;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (req != null && req.isForMainFrame() && req.getUrl() != null && !mayFillMainFrame(req.getUrl())) {
                    return new WebResourceResponse("text/plain", "utf-8",
                            new java.io.ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                if (handler != null) handler.cancel();
                statusNotice.setText("TLS certificate check failed. Sign-in halted for safety.");
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                inspectCookies(url, true);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                inspectCookies(url, false);
            }
        });

        col.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(statusNotice, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(lwv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        googleLoginWebView = lwv;
        googleLoginContainer = overlay;
        rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        lwv.loadUrl(startUrl);
    }

    private static String mergeCookieStrings(String... cookieHeaders) {
        java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
        for (String h : cookieHeaders) {
            if (h == null || h.trim().isEmpty()) continue;
            for (String part : h.split(";")) {
                String p = part.trim();
                int eq = p.indexOf('=');
                if (eq > 0) {
                    String k = p.substring(0, eq).trim();
                    String v = p.substring(eq + 1).trim();
                    if (!k.isEmpty() && !v.isEmpty()) map.put(k, v);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : map.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static boolean hasSapisidSession(String c) {
        if (c == null || c.isEmpty()) return false;
        boolean hasSap = c.contains("SAPISID=") || c.contains("__Secure-3PAPISID=") || c.contains("__Secure-1PAPISID=");
        boolean hasSid = c.contains("SID=") || c.contains("__Secure-3PSID=") || c.contains("__Secure-1PSID=") || c.contains("LOGIN_INFO=");
        return hasSap && hasSid;
    }

    private static void clearTransientLoginWebViewState() {
        try {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            WebStorage.getInstance().deleteAllData();
        } catch (Throwable ignored) {}
    }

    private void closeGoogleSignInOverlay() {
        if (googleLoginContainer != null && rootLayout != null) {
            try { rootLayout.removeView(googleLoginContainer); } catch (Throwable ignored) {}
        }
        if (googleLoginWebView != null) {
            try {
                googleLoginWebView.stopLoading();
                googleLoginWebView.clearHistory();
                googleLoginWebView.clearCache(true);
                googleLoginWebView.destroy();
            } catch (Throwable ignored) {}
        }
        clearTransientLoginWebViewState();
        googleLoginContainer = null;
        googleLoginWebView = null;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        boolean nativeVisible = nativePlayerView != null && nativePlayerView.getVisibility() == View.VISIBLE;
        if (nativeVisible) {
            pinchTracking = false;
        } else if (ev != null && googleLoginContainer == null && webView != null) {
            int action = ev.getActionMasked();
            int count = ev.getPointerCount();
            if (count >= 2) {
                float dx = ev.getX(1) - ev.getX(0);
                float dy = ev.getY(1) - ev.getY(0);
                float span = (float) Math.hypot(dx, dy);
                if (!pinchTracking || action == MotionEvent.ACTION_POINTER_DOWN) {
                    pinchTracking = true;
                    pinchStartSpan = Math.max(span, 24f);
                    pinchLastReportedSpan = pinchStartSpan;
                    pinchLastScale = 1.0f;
                    webView.evaluateJavascript("window.__ktOnPinch && window.__ktOnPinch(1.0,'start')", null);
                } else if (action == MotionEvent.ACTION_MOVE && pinchStartSpan > 1f) {
                    float scale = span / pinchStartSpan;
                    pinchLastScale = scale;
                    if (Math.abs(span - pinchLastReportedSpan) >= 14f) {
                        pinchLastReportedSpan = span;
                        final String js = String.format(java.util.Locale.US,
                                "window.__ktOnPinch && window.__ktOnPinch(%.3f,'move')", scale);
                        webView.evaluateJavascript(js, null);
                    }
                }
            }
            if (pinchTracking && (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                pinchTracking = false;
                final String js = String.format(java.util.Locale.US,
                        "window.__ktOnPinch && window.__ktOnPinch(%.3f,'end')", pinchLastScale);
                webView.evaluateJavascript(js, null);
            }
        }
        return super.dispatchTouchEvent(ev);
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
        updateKeepScreenOnFlag();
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
        if (googleLoginContainer != null) {
            closeGoogleSignInOverlay();
            return;
        }
        if (customVideoView != null) {
            exitCustomFullscreen();
            return;
        }
        if (appFullscreen) {
            setAppFullscreen(false);
            if (webView != null) {
                webView.evaluateJavascript("window.__ktExitFullscreenUi && window.__ktExitFullscreenUi();", null);
            }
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
        updateKeepScreenOnFlag();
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
        if (nativePlayerView != null && nativePlayerView.getVisibility() == View.VISIBLE) {
            nativePlayerView.post(() -> {
                if (nativePlayerView == null) return;
                if (isInPictureInPictureMode) {
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
                    lp.leftMargin = 0;
                    lp.topMargin = 0;
                    nativePlayerView.setLayoutParams(lp);
                    nativePlayerView.setFullscreenState(false);
                    nativePlayerView.setMiniMode(true);
                }
            });
        }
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
        closeGoogleSignInOverlay();
        if (nativePlayerView != null) {
            try {
                nativePlayerView.stop();
                if (rootLayout != null) rootLayout.removeView(nativePlayerView);
            } catch (Throwable ignored) {}
            nativePlayerView = null;
        }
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
