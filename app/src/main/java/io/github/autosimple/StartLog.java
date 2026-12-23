package io.github.autosimple;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** The last few start and connection events, kept across restarts. There is no other way to look inside the car. */
final class StartLog {
    private static final int MAX_LINES = 40;
    private static boolean processLogged;

    private StartLog() {}

    static synchronized void add(Context context, String event) {
        if (!processLogged) {
            processLogged = true;
            add(context, "app process started");
        }
        long up = SystemClock.elapsedRealtime() / 1000;
        String line = new SimpleDateFormat("dd HH:mm:ss", Locale.US).format(new Date())
                + " [on " + (up < 600 ? up + " s" : up / 60 + " min") + ", " + Process.myPid() + "] " + event;
        String[] old = read(context).split("\n");
        StringBuilder text = new StringBuilder(line);
        for (int i = 0; i < old.length && i < MAX_LINES - 1; i++) text.append('\n').append(old[i]);
        save(context, text.toString());
    }

    /** Newest first. */
    static String read(Context context) { return prefs(context).getString("lines", ""); }

    @SuppressLint("ApplySharedPref") // The ignition may cut the power at any moment.
    private static void save(Context context, String text) { prefs(context).edit().putString("lines", text).commit(); }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("startlog", Context.MODE_PRIVATE);
    }
}
