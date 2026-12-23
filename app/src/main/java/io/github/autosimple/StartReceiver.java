package io.github.autosimple;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Opens the app when the unit starts or wakes up, or when the known phone's Bluetooth connects.
 * Used twice: declared in the manifest, and registered by {@link WatchService} for the events that
 * Android delivers only to running apps.
 */
public final class StartReceiver extends BroadcastReceiver {
    /** Hidden Android constants: the car side of the music and calls links. */
    static final String MUSIC_LINK = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED";
    static final String CALLS_LINK = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";

    /** A shorter dark screen is somebody using the screen button, not the ignition. */
    private static final int SLEEP_MS = 20_000;
    /** One start of the car causes several events. */
    private static final int REPEAT_MS = 10_000;
    /** The unit's own launcher may cover the app while it starts, so look again after these delays. */
    private static final int[] LOOK_AGAIN_MS = {4000, 12_000};

    private static final Handler ui = new Handler(Looper.getMainLooper());
    // All on the UI thread.
    private static long screenOffMs;
    private static long openedMs = -REPEAT_MS;

    private final String source;

    public StartReceiver() { this("system"); }
    StartReceiver(String source) { this.source = source; }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = String.valueOf(intent.getAction());
        String name = source + ": " + action.substring(action.lastIndexOf('.') + 1);
        long now = SystemClock.elapsedRealtime(); // keeps counting while the unit sleeps
        String phone = Settings.phone(context);
        switch (action) {
            case BluetoothDevice.ACTION_ACL_CONNECTED:
            case MUSIC_LINK:
            case CALLS_LINK:
                if (!action.equals(BluetoothDevice.ACTION_ACL_CONNECTED)) {
                    int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                    if (state != BluetoothProfile.STATE_CONNECTED) return;
                    name = source + (action.equals(MUSIC_LINK) ? ": music connected" : ": calls connected");
                }
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (phone == null || device == null || !phone.equals(device.getAddress())) {
                    StartLog.add(context, name + ", not the known phone");
                    return;
                }
                break;
            case Intent.ACTION_SCREEN_OFF:
                screenOffMs = now;
                StartLog.add(context, name);
                return;
            case Intent.ACTION_SCREEN_ON:
                long dark = screenOffMs == 0 ? 0 : now - screenOffMs;
                name += " after " + dark / 1000 + " s";
                if (dark < SLEEP_MS) {
                    StartLog.add(context, name);
                    return;
                }
                break;
            default: // the start and wake-up events listed in the manifest
        }
        StartLog.add(context, name);
        WatchService.update(context);
        open(context);
    }

    /** UI thread. Brings the app to the front, unless it is off in Settings or video is running. */
    static void open(Context anyContext) {
        final Context context = anyContext.getApplicationContext();
        // Until the automatic connection has worked once, there is no phone to open for.
        if (Settings.phone(context) == null || !Settings.autoOpen(context)) {
            StartLog.add(context, "not opening: no known phone, or off in Settings");
            return;
        }
        if (MainActivity.isProjecting()) {
            StartLog.add(context, "not opening: already projecting");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - openedMs < REPEAT_MS) return;
        openedMs = now;
        launch(context);
        ui.removeCallbacksAndMessages(null);
        for (int delay : LOOK_AGAIN_MS) {
            ui.postDelayed(new Runnable() {
                public void run() { if (!MainActivity.visible) launch(context); }
            }, delay);
        }
    }

    private static void launch(Context context) {
        StartLog.add(context, "opening the app");
        context.startActivity(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.PHONE_ARRIVED, true));
    }
}
