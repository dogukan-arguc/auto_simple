package io.github.autosimple;

import android.content.Context;
import android.content.SharedPreferences;

/** The few choices the app remembers. */
final class Settings {
    private static final String PHONE = "phone", AUTO_OPEN = "autoOpen", MUSIC_APP = "musicApp", PHONE_MIC = "phoneMic";

    private Settings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    /** Bluetooth address of the phone that last connected automatically, or null. */
    static String phone(Context c) { return prefs(c).getString(PHONE, null); }
    static void setPhone(Context c, String address) { prefs(c).edit().putString(PHONE, address).apply(); }

    /** Open the app by itself when that phone's Bluetooth connects. */
    static boolean autoOpen(Context c) { return prefs(c).getBoolean(AUTO_OPEN, true); }
    static void setAutoOpen(Context c, boolean on) { prefs(c).edit().putBoolean(AUTO_OPEN, on).apply(); }

    /** Launcher icon (component name) of the unit's Bluetooth music app, or null. */
    static String musicApp(Context c) { return prefs(c).getString(MUSIC_APP, null); }
    static void setMusicApp(Context c, String name) { prefs(c).edit().putString(MUSIC_APP, name).apply(); }

    static boolean phoneMic(Context c) { return prefs(c).getBoolean(PHONE_MIC, true); }
    static void setPhoneMic(Context c, boolean on) { prefs(c).edit().putBoolean(PHONE_MIC, on).apply(); }
}
