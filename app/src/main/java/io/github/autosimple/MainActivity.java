package io.github.autosimple;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The whole user interface: the video, or a line of status text when there is none. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Session.Listener, Wireless.Listener {
    private static final int RETRY_MS = 3000;
    private static final int CHECK_MS = 5000;
    /** How long the music app gets to take over the sound before we come back. */
    private static final int MUSIC_APP_MS = 2500;
    /** The phone usually calls well within this time after Bluetooth connects. */
    private static final int PHONE_SILENT_MS = 60_000;
    private static final String HELP = "\n\nAutomatic: connect the phone's Bluetooth to this screen while this app is open."
            + "\nManual: connect this screen to the phone's hotspot, then on the phone open"
            + "\nAndroid Auto settings > menu > Start head unit server.";

    /** Intent extra: the known phone's Bluetooth has just connected. */
    static final String PHONE_ARRIVED = "phoneArrived";
    /** The phone answers our ping every 4 s. A longer silence means the unit slept or the phone left. */
    private static final int STALE_MS = 6000;
    /** A phone that comes back sooner than this was a dropout, so it does not pull the app to the front. */
    private static final int DROPOUT_MS = 60_000;

    /** Whether the app is on the screen. Used on the UI thread. */
    static boolean visible;
    /** The session that is sending video, or null. Used on the UI thread. */
    private static Session projector;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable retry = new Runnable() {
        public void run() { connect(); }
    };
    private final Runnable check = new Runnable() {
        public void run() {
            checkBluetooth();
            ui.postDelayed(this, CHECK_MS);
        }
    };
    private SurfaceView screen;
    private View statusPage;
    private TextView status;
    private Wireless wireless;
    /** A connection the phone made while another session was still ending. */
    private SocketChannel incoming;
    private WifiManager.WifiLock wifiLock;
    private Session session;
    private boolean showingVideo;
    /** Set by the Back button: wait for a tap instead of reconnecting. */
    private boolean paused;
    private String message = "Looking for the phone...";
    private String lastStats = "";
    private boolean musicAppOpened;
    private boolean bluetoothRestarted;
    private long projectedMs = -DROPOUT_MS;

    /** True while video is really running, so that Bluetooth events do not pull the app to the front. */
    static boolean isProjecting() { return projector != null && projector.silenceMs() < STALE_MS; }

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
                    resume();
                }
                return true;
            }
        });
        status = new TextView(this);
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        Button settings = new Button(this);
        settings.setText("Settings");
        settings.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) { showSettings(); }
        });
        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(Color.BLACK); // hides the last video frame
        page.addView(status);
        page.addView(settings, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
        statusPage = page;
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        root.addView(statusPage);
        setContentView(root);

        wireless = new Wireless(this, this);
        wireless.start();
        StartLog.add(this, "app opened");
        WatchService.update(this);
        ui.post(check);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!intent.getBooleanExtra(PHONE_ARRIVED, false)) return;
        // Left over from before the unit slept. onClosed connects again.
        if (projector != null && !isProjecting()) projector.close("The unit was asleep");
        resume();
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
        ui.removeCallbacksAndMessages(null);
        wireless.stop();
        if (session != null) session.close("App closed");
        session = null;
        projector = null;
        visible = false;
        closeIncoming();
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
            wireless.setAccepting(false);
            session.close("Stopped");
        } else {
            super.onBackPressed();
        }
    }

    private void resume() {
        paused = false;
        wireless.setAccepting(session == null || projector == null || session.isIncoming);
        connect();
    }

    private void connect() {
        ui.removeCallbacks(retry);
        if (session != null || !visible && incoming == null) return;
        wifiLock.acquire();
        session = new Session(this, incoming, this);
        incoming = null;
        if (screen.getHolder().getSurface().isValid()) session.setSurface(screen.getHolder().getSurface());
        session.start();
    }

    private void showStatus(String text) {
        message = text;
        if (projector != null) projectedMs = SystemClock.elapsedRealtime();
        projector = null;
        showingVideo = false;
        status.setText(message + "\n\n" + wireless.describe() + (paused ? "" : HELP) + lastStats);
        statusPage.setVisibility(View.VISIBLE);
    }

    private void closeIncoming() {
        try {
            if (incoming != null) incoming.close();
        } catch (IOException ignored) {
            // Closing is best effort.
        }
        incoming = null;
    }

    // ---- Bluetooth helpers ----

    private void checkBluetooth() {
        if (!wireless.isMusicLinked()) musicAppOpened = false;
        if (!visible || paused) return;
        if (!musicAppOpened && wireless.isMusicLinked()) openMusicApp();
        // Only for a phone that has connected this way before, only once, and never during a call.
        AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (projector == null && !bluetoothRestarted && Settings.phone(this) != null
                && audio.getMode() == AudioManager.MODE_NORMAL && wireless.isPhoneSilent(PHONE_SILENT_MS)) {
            bluetoothRestarted = true;
            wireless.restartBluetooth();
        }
    }

    /** The unit plays Bluetooth music only after its own music app has been opened, so visit it briefly. */
    private void openMusicApp() {
        String name = Settings.musicApp(this);
        if (name == null) return;
        musicAppOpened = true;
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(ComponentName.unflattenFromString(name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException e) {
            return; // uninstalled since it was chosen
        }
        ui.postDelayed(new Runnable() {
            public void run() {
                // Not from the activity itself: Android would leave its task in the background.
                getApplicationContext().startActivity(new Intent(MainActivity.this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        }, MUSIC_APP_MS);
    }

    // ---- Settings ----

    private void showSettings() {
        final String music = Settings.musicApp(this);
        String[] items = {
                "Open this app when the phone connects: " + (Settings.autoOpen(this) ? "ON" : "OFF"),
                "Bluetooth music app to open first: " + (music == null ? "none" : music),
                "Restart Bluetooth, so the phone looks for this screen again",
                "Start log (photograph it when the app did not open by itself)"};
        new AlertDialog.Builder(this).setTitle("Settings").setItems(items, new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface dialog, int which) {
                if (which == 0) Settings.setAutoOpen(MainActivity.this, !Settings.autoOpen(MainActivity.this));
                if (which == 1) chooseMusicApp();
                if (which == 2) wireless.restartBluetooth();
                if (which == 3) showStartLog();
                if (which == 0) {
                    WatchService.update(MainActivity.this);
                    showSettings();
                }
            }
        }).show();
    }

    private void showStartLog() {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Start log, newest first")
                .setMessage(StartLog.read(this)).show();
        ((TextView) dialog.findViewById(android.R.id.message)).setTextSize(13);
    }

    private void chooseMusicApp() {
        PackageManager packages = getPackageManager();
        final List<String> names = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        names.add(null);
        labels.add("None");
        List<ResolveInfo> apps = packages.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        Collections.sort(apps, new ResolveInfo.DisplayNameComparator(packages));
        for (ResolveInfo app : apps) {
            if (app.activityInfo.packageName.equals(getPackageName())) continue;
            // The exact icon: one vendor package may hold several apps, such as calls and music.
            names.add(new ComponentName(app.activityInfo.packageName, app.activityInfo.name).flattenToShortString());
            labels.add(app.loadLabel(packages) + "  (" + app.activityInfo.packageName + ")");
        }
        new AlertDialog.Builder(this).setTitle("Bluetooth music app")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        Settings.setMusicApp(MainActivity.this, names.get(which));
                        musicAppOpened = false;
                    }
                }).show();
    }

    // ---- Wireless, on its own threads ----

    @Override
    public void onWirelessStatus() {
        ui.post(new Runnable() {
            public void run() { if (!showingVideo) showStatus(message); }
        });
    }

    @Override
    public void onPhoneConnected(final SocketChannel phone) {
        ui.post(new Runnable() {
            public void run() {
                closeIncoming();
                incoming = phone;
                if (isDestroyed()) {
                    closeIncoming();
                    return;
                }
                if (!visible && projector == null && SystemClock.elapsedRealtime() - projectedMs > DROPOUT_MS) {
                    StartReceiver.open(MainActivity.this);
                }
                if (session == null) connect();
                else session.close("The phone connected again"); // onClosed starts the new session
            }
        });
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
                projector = session;
                StartLog.add(MainActivity.this, "video started");
                WatchService.update(MainActivity.this); // the phone may be known only now
                // The manual connection works, so do not let an automatic one interrupt it.
                if (!session.isIncoming) wireless.setAccepting(false);
                statusPage.setVisibility(View.GONE);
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
                boolean wasIncoming = session.isIncoming;
                if (projector != null) StartLog.add(MainActivity.this, "video ended: " + reason);
                session = null;
                wifiLock.release();
                if (stats.framesReceived > 0) lastStats = "\n\n" + stats.summary();
                if (paused) closeIncoming();
                wireless.setAccepting(!paused);
                showStatus(reason + (paused ? "\nTap to connect again" : ""));
                if (incoming != null) {
                    connect();
                    return;
                }
                if (wasIncoming) wireless.hangUp(); // the phone calls again by itself
                if (visible && !paused) ui.postDelayed(retry, RETRY_MS);
            }
        });
    }
}
