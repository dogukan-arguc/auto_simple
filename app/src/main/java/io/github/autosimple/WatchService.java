package io.github.autosimple;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the app's process alive while the car is off, and listens for the events that Android gives
 * only to running apps, such as the screen turning on. It has no timers, so it costs no CPU time.
 */
public final class WatchService extends Service {
    private static final String CHANNEL = "watch";
    private final StartReceiver receiver = new StartReceiver("service");

    /** Runs only when there is a known phone to open the app for. */
    static void update(Context context) {
        Intent service = new Intent(context, WatchService.class);
        if (Settings.phone(context) == null || !Settings.autoOpen(context)) context.stopService(service);
        else if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service);
        else context.startService(service);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        IntentFilter events = new IntentFilter(Intent.ACTION_SCREEN_ON);
        events.addAction(Intent.ACTION_SCREEN_OFF);
        events.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        events.addAction(StartReceiver.MUSIC_LINK);
        events.addAction(StartReceiver.CALLS_LINK);
        registerReceiver(receiver, events);
        StartLog.add(this, "watching for the phone");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification.Builder note;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "Waiting for the phone", NotificationManager.IMPORTANCE_MIN));
            note = new Notification.Builder(this, CHANNEL);
        } else {
            note = new Notification.Builder(this).setPriority(Notification.PRIORITY_MIN);
        }
        startForeground(1, note.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Opens when the phone connects").build());
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(receiver);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
