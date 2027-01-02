package dev.korus.kortube;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PorterDuff;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class NativePlayerView extends FrameLayout implements TextureView.SurfaceTextureListener {

    public interface Listener {
        void onPlaybackState(boolean playing, int posSec, int durSec);
        void onCompleted();
        void onErrorFallback(String reason);
        void onToggleFullscreen(boolean fullscreen);
        void onMinimizeToMini();
        float getBrightness();
        void setBrightness(float level);
        int adjustVolume(int deltaPct);
    }

    private final Listener listener;
    private final TextureView textureView;
    private final FrameLayout controlsOverlay;
    private final TextView hudPill;
    private final Button centerPlayBtn;
    private final TextView timeText;
    private final SeekBar seekBar;
    private final Button zoomBtn;
    private final Button lockBtn;
    private final Button fsBtn;
    private final Button unlockBtn;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Surface mediaSurface;
    private MediaPlayer mediaPlayer;
    private volatile boolean prepared = false;
    private volatile boolean active = false;
    private volatile boolean fullScreen = false;
    private volatile boolean zoomToFill = false;
    private volatile boolean touchLocked = false;
    private volatile boolean miniMode = false;

    private int videoWidth = 16;
    private int videoHeight = 9;
    private float userSpeed = 1.0f;
    private int pendingSeekSec = 0;

    private boolean isPinching = false;
    private boolean pinchHandled = false;
    private float touchStartX = 0f, touchStartY = 0f;
    private String dragMode = "";
    private float dragStartBright = 0.7f;
    private int dragVolAccum = 0;
    private int dragScrubDelta = 0;
    private boolean holdBoost = false;
    private long lastTapTime = 0L;
    private String lastTapSide = "";
    private boolean seekingByUser = false;

    private final ScaleGestureDetector scaleDetector;

    private final Runnable hideControlsTask = () -> hideControlsIfReady();

    private final Runnable hideHudTask = () -> hideHudNow();

    private void hideControlsIfReady() {
        if (!seekingByUser && prepared && mediaPlayer != null && isPlayingNow()) {
            controlsOverlay.setVisibility(View.GONE);
        }
    }

    private void hideHudNow() {
        hudPill.setVisibility(View.GONE);
    }

    private final Runnable holdBoostTask = () -> {
        if (active && prepared && !touchLocked && !isPinching && dragMode.isEmpty()) {
            holdBoost = true;
            applyPlaybackSpeed(2.0f);
            showHud("2.0x Speed >>");
        }
    };

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            updateProgressUi();
            handler.postDelayed(this, 500);
        }
    };

    public NativePlayerView(Context ctx, Listener listener) {
        super(ctx);
        this.listener = listener;
        setBackgroundColor(Color.BLACK);

        textureView = new TextureView(ctx);
        textureView.setSurfaceTextureListener(this);
        addView(textureView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        controlsOverlay = new FrameLayout(ctx);
        controlsOverlay.setBackgroundColor(Color.parseColor("#33000000"));
        addView(controlsOverlay, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        centerPlayBtn = makeGlassButton("||", "#ccff0026");
        centerPlayBtn.setTextSize(18f);
        LayoutParams cpLp = new LayoutParams(dp(58), dp(58), Gravity.CENTER);
        controlsOverlay.addView(centerPlayBtn, cpLp);
        centerPlayBtn.setOnClickListener(v -> {
            togglePlayPause();
            scheduleControlsHide();
        });

        LinearLayout bottomBar = new LinearLayout(ctx);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setPadding(dp(12), dp(8), dp(12), dp(10));
        bottomBar.setBackgroundColor(Color.parseColor("#aa070709"));
        LayoutParams bbLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        controlsOverlay.addView(bottomBar, bbLp);

        seekBar = new SeekBar(ctx);
        if (seekBar.getProgressDrawable() != null) {
            seekBar.getProgressDrawable().setColorFilter(Color.parseColor("#ff0026"), PorterDuff.Mode.SRC_IN);
        }
        if (seekBar.getThumb() != null) {
            seekBar.getThumb().setColorFilter(Color.parseColor("#ff334d"), PorterDuff.Mode.SRC_IN);
        }
        seekBar.setMax(1000);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && prepared && mediaPlayer != null) {
                    int dur = Math.max(0, mediaPlayer.getDuration());
                    int targetMs = Math.round((progress / 1000f) * dur);
                    timeText.setText(fmtSec(targetMs / 1000) + " / " + fmtSec(dur / 1000));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                seekingByUser = true;
                handler.removeCallbacks(hideControlsTask);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                seekingByUser = false;
                if (prepared && mediaPlayer != null) {
                    int dur = Math.max(0, mediaPlayer.getDuration());
                    int targetMs = Math.round((sb.getProgress() / 1000f) * dur);
                    seekToMs(targetMs);
                }
                scheduleControlsHide();
            }
        });
        bottomBar.addView(seekBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        timeText = new TextView(ctx);
        timeText.setText("0:00 / 0:00");
        timeText.setTextColor(Color.WHITE);
        timeText.setTextSize(12f);
        row.addView(timeText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        zoomBtn = makeGlassButton("Fill", "#33ffffff");
        zoomBtn.setOnClickListener(v -> {
            setZoomToFill(!zoomToFill);
            scheduleControlsHide();
        });
        row.addView(zoomBtn, pillParams());

        lockBtn = makeGlassButton("Lock", "#33ffffff");
        lockBtn.setOnClickListener(v -> setTouchLocked(true));
        row.addView(lockBtn, pillParams());

        fsBtn = makeGlassButton("Full", "#cca30016");
        fsBtn.setOnClickListener(v -> {
            listener.onToggleFullscreen(!fullScreen);
            scheduleControlsHide();
        });
        row.addView(fsBtn, pillParams());

        hudPill = new TextView(ctx);
        hudPill.setTextColor(Color.WHITE);
        hudPill.setTextSize(13f);
        hudPill.setPadding(dp(16), dp(7), dp(16), dp(7));
        GradientDrawable hudBg = new GradientDrawable();
        hudBg.setColor(Color.parseColor("#dd0e0e14"));
        hudBg.setCornerRadius(dp(99));
        hudBg.setStroke(dp(1), Color.parseColor("#ff0026"));
        hudPill.setBackground(hudBg);
        hudPill.setVisibility(View.GONE);
        addView(hudPill, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        ((LayoutParams) hudPill.getLayoutParams()).topMargin = dp(16);

        unlockBtn = makeGlassButton("Screen Locked · Tap to Unlock", "#dda30016");
        unlockBtn.setVisibility(View.GONE);
        unlockBtn.setOnClickListener(v -> setTouchLocked(false));
        LayoutParams ulLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        ulLp.bottomMargin = dp(20);
        addView(unlockBtn, ulLp);

        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                isPinching = true;
                pinchHandled = false;
                handler.removeCallbacks(holdBoostTask);
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                if (touchLocked || miniMode || pinchHandled) return true;
                float factor = detector.getScaleFactor();
                int scalePct = Math.round(factor * 100f);
                if (scalePct >= 114 || scalePct <= 86) {
                    int nextMode;
                    if (NativeBridge.isNativeLoaded()) {
                        nextMode = NativeBridge.nativeKorNextPinchMode(fullScreen ? 1 : 0, zoomToFill ? 1 : 0, scalePct);
                    } else {
                        nextMode = scalePct >= 114 ? (fullScreen ? 2 : 1) : (zoomToFill ? 1 : 0);
                    }
                    pinchHandled = true;
                    if (nextMode == 2) {
                        if (!fullScreen) listener.onToggleFullscreen(true);
                        setZoomToFill(true);
                    } else if (nextMode == 1) {
                        if (!fullScreen) listener.onToggleFullscreen(true);
                        setZoomToFill(false);
                        showHud(fullScreen && zoomToFill ? "Original" : "Fullscreen");
                    } else {
                        setZoomToFill(false);
                        if (fullScreen) listener.onToggleFullscreen(false);
                        showHud("Original");
                    }
                }
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                isPinching = false;
                pinchHandled = false;
            }
        });

        setOnTouchListener(this::handleTouch);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams pillParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
        lp.leftMargin = dp(6);
        return lp;
    }

    private Button makeGlassButton(String text, String hexBg) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(11.5f);
        b.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexBg));
        bg.setCornerRadius(dp(99));
        bg.setStroke(dp(1), Color.parseColor("#44ffffff"));
        b.setBackground(bg);
        return b;
    }

    private void showHud(String msg) {
        hudPill.setText(msg);
        hudPill.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideHudTask);
        handler.postDelayed(hideHudTask, 1200);
    }

    private void scheduleControlsHide() {
        handler.removeCallbacks(hideControlsTask);
        handler.postDelayed(hideControlsTask, 2800);
    }

    public void setFullscreenState(boolean fs) {
        this.fullScreen = fs;
        fsBtn.setText(fs ? "Exit" : "Full");
        if (!fs && touchLocked) setTouchLocked(false);
        post(this::applyVideoMatrix);
    }

    public void setMiniMode(boolean mini) {
        this.miniMode = mini;
        if (mini) {
            controlsOverlay.setVisibility(View.GONE);
            unlockBtn.setVisibility(View.GONE);
        }
        post(this::applyVideoMatrix);
    }

    public void setZoomToFill(boolean fill) {
        this.zoomToFill = fill;
        zoomBtn.setText(fill ? "Fit" : "Fill");
        applyVideoMatrix();
        showHud(fill ? "Zoomed to fill" : "Original");
    }

    private void setTouchLocked(boolean locked) {
        this.touchLocked = locked;
        if (locked) {
            controlsOverlay.setVisibility(View.GONE);
            unlockBtn.setVisibility(View.VISIBLE);
            showHud("Screen Locked");
        } else {
            unlockBtn.setVisibility(View.GONE);
            controlsOverlay.setVisibility(View.VISIBLE);
            scheduleControlsHide();
            showHud("Unlocked");
        }
    }

    private boolean handleTouch(View v, MotionEvent ev) {
        if (!active) return false;
        if (miniMode) {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                listener.onMinimizeToMini();
            }
            return true;
        }
        if (touchLocked) return true;

        scaleDetector.onTouchEvent(ev);
        int action = ev.getActionMasked();
        if (ev.getPointerCount() >= 2) {
            handler.removeCallbacks(holdBoostTask);
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                touchStartX = ev.getX();
                touchStartY = ev.getY();
                dragMode = "";
                dragVolAccum = 0;
                dragScrubDelta = 0;
                dragStartBright = listener.getBrightness();
                handler.removeCallbacks(holdBoostTask);
                handler.postDelayed(holdBoostTask, 360);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (isPinching) return true;
                float dx = ev.getX() - touchStartX;
                float dy = ev.getY() - touchStartY;
                if (Math.hypot(dx, dy) > dp(14)) {
                    handler.removeCallbacks(holdBoostTask);
                }
                int w = Math.max(1, getWidth());
                int h = Math.max(1, getHeight());
                if (dragMode.isEmpty() && Math.abs(dx) > dp(24) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                    dragMode = "scrub";
                } else if (dragMode.isEmpty() && fullScreen && Math.abs(dy) > dp(22) && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    float relX = touchStartX / (float) w;
                    if (relX < 0.36f) dragMode = "bright";
                    else if (relX > 0.64f) dragMode = "vol";
                }
                if ("scrub".equals(dragMode)) {
                    dragScrubDelta = Math.round(dx / Math.max(1, dp(5)));
                    showHud((dragScrubDelta >= 0 ? "+" : "") + dragScrubDelta + "s");
                } else if ("bright".equals(dragMode)) {
                    int rawPct = Math.round((dragStartBright + (-dy / (float) h) * 0.9f) * 100f);
                    int clampedPct = NativeBridge.isNativeLoaded()
                            ? NativeBridge.nativeKorClampPct(rawPct)
                            : Math.max(5, Math.min(100, rawPct));
                    listener.setBrightness(clampedPct / 100f);
                    showHud("Brightness " + clampedPct + "%");
                } else if ("vol".equals(dragMode)) {
                    int step = -Math.round((dy / (float) h) * 35f);
                    if (Math.abs(step - dragVolAccum) >= 3) {
                        int diff = step - dragVolAccum;
                        dragVolAccum = step;
                        int pct = listener.adjustVolume(diff);
                        showHud("Volume " + pct + "%");
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(holdBoostTask);
                if (holdBoost) {
                    holdBoost = false;
                    applyPlaybackSpeed(userSpeed);
                    showHud(String.format(Locale.US, "%.1fx Speed", userSpeed));
                    return true;
                }
                if ("scrub".equals(dragMode)) {
                    if (Math.abs(dragScrubDelta) >= 2 && prepared && mediaPlayer != null) {
                        seekBySec(dragScrubDelta);
                        showHud((dragScrubDelta >= 0 ? "+" : "") + dragScrubDelta + "s");
                    }
                    dragMode = "";
                    return true;
                }
                if ("bright".equals(dragMode) || "vol".equals(dragMode)) {
                    dragMode = "";
                    return true;
                }
                float fdx = ev.getX() - touchStartX;
                float fdy = ev.getY() - touchStartY;
                if (fdy < -dp(52) && Math.abs(fdy) > Math.abs(fdx) * 1.2f) {
                    if (!fullScreen) {
                        listener.onToggleFullscreen(true);
                        showHud("Fullscreen");
                    }
                    return true;
                }
                if (fdy > dp(56) && Math.abs(fdy) > Math.abs(fdx) * 1.2f) {
                    if (fullScreen) {
                        listener.onToggleFullscreen(false);
                        showHud("Portrait");
                    } else {
                        listener.onMinimizeToMini();
                    }
                    return true;
                }
                if (Math.abs(fdx) < dp(16) && Math.abs(fdy) < dp(16)) {
                    long now = System.currentTimeMillis();
                    String side = ev.getX() < (getWidth() / 2f) ? "L" : "R";
                    if (now - lastTapTime < 320 && side.equals(lastTapSide)) {
                        lastTapTime = 0L;
                        int delta = "R".equals(side) ? 10 : -10;
                        seekBySec(delta);
                        showHud("R".equals(side) ? "+10s" : "-10s");
                    } else {
                        lastTapTime = now;
                        lastTapSide = side;
                        if (controlsOverlay.getVisibility() == View.VISIBLE) {
                            controlsOverlay.setVisibility(View.GONE);
                        } else {
                            controlsOverlay.setVisibility(View.VISIBLE);
                            scheduleControlsHide();
                        }
                    }
                }
                return true;
        }
        return false;
    }

    public void startStream(String url, String ua, float speed, int startSec) {
        stop();
        if (url == null || url.isEmpty()) {
            listener.onErrorFallback("empty_url");
            return;
        }
        active = true;
        prepared = false;
        userSpeed = speed > 0f ? speed : 1.0f;
        pendingSeekSec = Math.max(0, startSec);
        controlsOverlay.setVisibility(miniMode ? View.GONE : View.VISIBLE);
        centerPlayBtn.setText("...");

        MediaPlayer mp = new MediaPlayer();
        mediaPlayer = mp;
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
        if (mediaSurface != null) {
            mp.setSurface(mediaSurface);
        }
        mp.setOnVideoSizeChangedListener((m, w, h) -> {
            if (w > 0 && h > 0) {
                videoWidth = w;
                videoHeight = h;
                post(this::applyVideoMatrix);
            }
        });
        mp.setOnPreparedListener(m -> {
            if (mediaPlayer != m || !active) return;
            prepared = true;
            if (pendingSeekSec > 0) {
                try { m.seekTo(pendingSeekSec * 1000); } catch (Throwable ignored) {}
            }
            applyPlaybackSpeed(userSpeed);
            m.start();
            centerPlayBtn.setText("||");
            applyVideoMatrix();
            updateProgressUi();
            scheduleControlsHide();
            handler.removeCallbacks(tickTask);
            handler.postDelayed(tickTask, 500);
        });
        mp.setOnCompletionListener(m -> {
            if (mediaPlayer != m) return;
            centerPlayBtn.setText(">");
            listener.onPlaybackState(false, m.getDuration() / 1000, m.getDuration() / 1000);
            listener.onCompleted();
        });
        mp.setOnErrorListener((m, what, extra) -> {
            if (mediaPlayer != m) return true;
            stop();
            listener.onErrorFallback("mp_err_" + what + "_" + extra);
            return true;
        });

        try {
            Map<String, String> headers = new HashMap<>();
            if (ua != null && !ua.isEmpty()) headers.put("User-Agent", ua);
            mp.setDataSource(getContext(), Uri.parse(url), headers);
            mp.prepareAsync();
        } catch (Throwable t) {
            stop();
            listener.onErrorFallback(t.getMessage() != null ? t.getMessage() : "source_err");
        }
    }

    public void stop() {
        active = false;
        prepared = false;
        handler.removeCallbacks(tickTask);
        handler.removeCallbacks(hideControlsTask);
        handler.removeCallbacks(holdBoostTask);
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    public boolean isPlayingNow() {
        try {
            return prepared && mediaPlayer != null && mediaPlayer.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void setPlaying(boolean play) {
        if (!prepared || mediaPlayer == null) return;
        try {
            if (play && !mediaPlayer.isPlaying()) {
                mediaPlayer.start();
                centerPlayBtn.setText("||");
            } else if (!play && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
                centerPlayBtn.setText(">");
            }
            updateProgressUi();
        } catch (Throwable ignored) {}
    }

    public void togglePlayPause() {
        setPlaying(!isPlayingNow());
    }

    public void seekBySec(int deltaSec) {
        if (!prepared || mediaPlayer == null) return;
        try {
            int dur = Math.max(0, mediaPlayer.getDuration());
            int cur = Math.max(0, mediaPlayer.getCurrentPosition());
            int next = Math.max(0, Math.min(dur > 0 ? dur : Integer.MAX_VALUE, cur + deltaSec * 1000));
            seekToMs(next);
        } catch (Throwable ignored) {}
    }

    public void seekToSec(int sec) {
        seekToMs(Math.max(0, sec) * 1000);
    }

    private void seekToMs(int ms) {
        if (!prepared || mediaPlayer == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                mediaPlayer.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
            } else {
                mediaPlayer.seekTo(ms);
            }
            updateProgressUi();
        } catch (Throwable ignored) {}
    }

    public void setPlaybackSpeed(float spd) {
        userSpeed = spd > 0f ? spd : 1.0f;
        applyPlaybackSpeed(userSpeed);
    }

    private void applyPlaybackSpeed(float spd) {
        if (Build.VERSION.SDK_INT >= 23 && prepared && mediaPlayer != null) {
            try {
                PlaybackParams pp = mediaPlayer.getPlaybackParams();
                if (pp == null) pp = new PlaybackParams();
                pp.setSpeed(Math.max(0.25f, Math.min(2.5f, spd)));
                mediaPlayer.setPlaybackParams(pp);
            } catch (Throwable ignored) {}
        }
    }

    private void updateProgressUi() {
        if (!prepared || mediaPlayer == null) return;
        try {
            int curMs = Math.max(0, mediaPlayer.getCurrentPosition());
            int durMs = Math.max(0, mediaPlayer.getDuration());
            boolean pl = mediaPlayer.isPlaying();
            if (!seekingByUser && durMs > 0) {
                seekBar.setProgress(Math.min(1000, Math.round((curMs * 1000f) / durMs)));
            }
            timeText.setText(fmtSec(curMs / 1000) + " / " + fmtSec(durMs / 1000));
            centerPlayBtn.setText(pl ? "||" : ">");
            listener.onPlaybackState(pl, curMs / 1000, durMs / 1000);
        } catch (Throwable ignored) {}
    }

    private static String fmtSec(int total) {
        int m = total / 60;
        int s = total % 60;
        return m + ":" + (s < 10 ? "0" : "") + s;
    }

    public void applyVideoMatrix() {
        int vw = textureView.getWidth();
        int vh = textureView.getHeight();
        if (vw <= 0 || vh <= 0 || videoWidth <= 0 || videoHeight <= 0) return;

        float sx = (float) vw / (float) videoWidth;
        float sy = (float) vh / (float) videoHeight;
        float scale = zoomToFill ? Math.max(sx, sy) : Math.min(sx, sy);
        float scaledW = videoWidth * scale;
        float scaledH = videoHeight * scale;

        Matrix m = new Matrix();
        m.setScale(scaledW / vw, scaledH / vh, vw / 2f, vh / 2f);
        textureView.setTransform(m);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyVideoMatrix();
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        if (mediaSurface != null) {
            try { mediaSurface.release(); } catch (Throwable ignored) {}
        }
        mediaSurface = new Surface(surface);
        if (mediaPlayer != null) {
            try { mediaPlayer.setSurface(mediaSurface); } catch (Throwable ignored) {}
        }
        applyVideoMatrix();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        applyVideoMatrix();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        if (mediaPlayer != null) {
            try { mediaPlayer.setSurface(null); } catch (Throwable ignored) {}
        }
        if (mediaSurface != null) {
            try { mediaSurface.release(); } catch (Throwable ignored) {}
            mediaSurface = null;
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
}
