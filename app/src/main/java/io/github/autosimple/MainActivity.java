package io.github.autosimple;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/** The whole user interface: the video, or a line of status text when there is none. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Session.Listener {
    private static final int RETRY_MS = 3000;
    private static final String HELP = "\n\nOn the phone: turn on the hotspot, then open Android Auto settings >"
            + "\nmenu > Start head unit server. Connect this screen to the hotspot.";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable retry = new Runnable() {
        public void run() { connect(); }
    };
    private SurfaceView screen;
    private TextView status;
    private WifiManager.WifiLock wifiLock;
    private Session session;
    private boolean visible;
    private boolean showingVideo;
    /** Set by the Back button: wait for a tap instead of reconnecting. */
    private boolean paused;
    private String lastStats = "";

    @SuppressLint("ClickableViewAccessibility") // Touches belong to the phone's interface, not to this view.
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "auto_simple:projection");
        wifiLock.setReferenceCounted(false);

        screen = new SurfaceView(this);
        screen.getHolder().addCallback(this);
        screen.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View view, MotionEvent event) {
                if (showingVideo && session != null) {
                    session.touch(event, view.getWidth(), view.getHeight());
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    paused = false;
                    connect();
                }
                return true;
            }
        });
        status = new TextView(this);
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        status.setBackgroundColor(Color.BLACK); // hides the last video frame
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        root.addView(status);
        setContentView(root);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        if (!paused) connect();
    }

    @Override
    protected void onStop() {
        // A running session stays connected, so returning from the radio or reverse camera is quick.
        visible = false;
        ui.removeCallbacks(retry);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (session != null) session.close("App closed");
        session = null;
        wifiLock.release();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /** First press ends the session and shows its measurements, second press leaves the app. */
    @Override
    public void onBackPressed() {
        if (session != null && showingVideo) {
            paused = true;
            session.close("Stopped");
        } else {
            super.onBackPressed();
        }
    }

    private void connect() {
        ui.removeCallbacks(retry);
        if (session != null || !visible) return;
        showStatus("Looking for the phone..." + HELP + lastStats);
        wifiLock.acquire();
        session = new Session(this, this);
        if (screen.getHolder().getSurface().isValid()) session.setSurface(screen.getHolder().getSurface());
        session.start();
    }

    private void showStatus(String text) {
        showingVideo = false;
        status.setText(text);
        status.setVisibility(View.VISIBLE);
    }

    // ---- Surface, on the UI thread ----

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (session != null) session.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (session != null) session.setSurface(null);
    }

    // ---- Session, on its reader thread ----

    @Override
    public void onStatus(final String text) {
        ui.post(new Runnable() {
            public void run() { if (session != null) showStatus(text); }
        });
    }

    @Override
    public void onVideoStarted() {
        ui.post(new Runnable() {
            public void run() {
                if (session == null) return;
                showingVideo = true;
                status.setVisibility(View.GONE);
            }
        });
    }

    @Override
    public void onExitRequested() {
        ui.post(new Runnable() {
            public void run() { moveTaskToBack(true); }
        });
    }

    @Override
    public void onClosed(final String reason, final Stats stats) {
        ui.post(new Runnable() {
            public void run() {
                if (session == null) return; // the activity is gone
                session = null;
                wifiLock.release();
                if (stats.framesReceived > 0) lastStats = "\n\n" + stats.summary();
                showStatus(reason + (paused ? "\nTap to connect again" : HELP) + lastStats);
                if (visible && !paused) ui.postDelayed(retry, RETRY_MS);
            }
        });
    }
}
