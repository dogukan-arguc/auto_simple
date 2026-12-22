package io.github.autosimple.probe;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.media.AudioManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Arrays;
import java.util.UUID;

/** Reads what the system really is, rather than what its settings screen claims. */
final class DeviceReport {
    private static final UUID ANDROID_AUTO_UUID =
            UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66");
    // Hidden BluetoothProfile constants for the car side of each link.
    private static final int A2DP_SINK = 11;
    private static final int HEADSET_CLIENT = 16;

    private final Context context;

    DeviceReport(Context context) { this.context = context; }

    String device() {
        StringBuilder out = new StringBuilder();
        line(out, "Real SDK", Build.VERSION.SDK_INT + "  (27 = Android 8.1)");
        line(out, "Claimed", "Android " + Build.VERSION.RELEASE);
        line(out, "Build", Build.FINGERPRINT);
        line(out, "Hardware", Build.HARDWARE + " / " + Build.BOARD + " / " + Build.MODEL);
        line(out, "Kernel", System.getProperty("os.version"));
        line(out, "ABIs", Arrays.toString(Build.SUPPORTED_ABIS));
        line(out, "CPU", Runtime.getRuntime().availableProcessors() + " cores, max kHz "
                + firstLine("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq", ""));
        line(out, "CPU flags", firstLine("/proc/cpuinfo", "Features"));
        line(out, "RAM", firstLine("/proc/meminfo", "MemTotal") + " | "
                + firstLine("/proc/meminfo", "MemAvailable"));

        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        line(out, "GLES", am.getDeviceConfigurationInfo().getGlEsVersion()
                + ", lowRam=" + am.isLowRamDevice());
        Display display = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        line(out, "Screen", metrics.widthPixels + "x" + metrics.heightPixels + " @ "
                + metrics.densityDpi + "dpi, " + display.getRefreshRate() + " Hz");
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        line(out, "Audio out", audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) + " Hz, "
                + audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) + " frames");

        out.append("\nH.264 decoders (max fps the codec declares)\n");
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (codec.isEncoder() || !Arrays.asList(codec.getSupportedTypes()).contains("video/avc")) continue;
            MediaCodecInfo.VideoCapabilities video =
                    codec.getCapabilitiesForType("video/avc").getVideoCapabilities();
            out.append("  ").append(codec.getName()).append('\n')
                    .append("    480p ").append(fps(video, 800, 480))
                    .append(" | 720p ").append(fps(video, 1280, 720))
                    .append(" | 1080p ").append(fps(video, 1920, 1080)).append('\n');
        }

        out.append("\nVendor apps\n  ");
        for (ApplicationInfo app : context.getPackageManager().getInstalledApplications(0)) {
            String name = app.packageName;
            boolean system = (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (system && !name.equals("android") && !name.startsWith("com.android.")
                    && !name.startsWith("com.google.") && !name.startsWith("com.mediatek.")) {
                out.append(name).append("  ");
            }
        }
        return out.append('\n').toString();
    }

    // targetSdk 28: the install-time BLUETOOTH permission is enough on every Android version.
    @SuppressLint("MissingPermission")
    String wireless() {
        StringBuilder out = new StringBuilder("WI-FI (connect to the phone hotspot first)\n");
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) {
            out.append("  none\n");
        } else {
            line(out, "Enabled", String.valueOf(wifi.isWifiEnabled()));
            line(out, "5 GHz", wifi.is5GHzBandSupported() ? "supported" : "NOT supported");
            WifiInfo info = wifi.getConnectionInfo();
            if (info != null && info.getIpAddress() != 0) {
                line(out, "Connected", info.getFrequency() + " MHz, " + info.getLinkSpeed() + " Mbps, "
                        + info.getRssi() + " dBm");
            } else {
                line(out, "Connected", "no");
            }
        }

        out.append("\nBLUETOOTH (connect the phone first)\n");
        BluetoothAdapter bluetooth = BluetoothAdapter.getDefaultAdapter();
        if (bluetooth == null) {
            return out.append("  Android sees no Bluetooth (probably a separate module)\n").toString();
        }
        line(out, "Enabled", String.valueOf(bluetooth.isEnabled()));
        line(out, "Name", bluetooth.getName());
        line(out, "Paired", bluetooth.getBondedDevices().size() + " devices visible to Android");
        line(out, "Calls link", state(bluetooth.getProfileConnectionState(HEADSET_CLIENT)));
        line(out, "Music link", state(bluetooth.getProfileConnectionState(A2DP_SINK)));
        String listen;
        try {
            BluetoothServerSocket socket =
                    bluetooth.listenUsingRfcommWithServiceRecord("Android Auto Wireless", ANDROID_AUTO_UUID);
            socket.close();
            listen = "OK";
        } catch (Exception e) {
            listen = "FAILED: " + e;
        }
        line(out, "AA service", listen);
        return out.toString();
    }

    private static String fps(MediaCodecInfo.VideoCapabilities video, int width, int height) {
        if (!video.isSizeSupported(width, height)) return "no";
        return String.valueOf(video.getSupportedFrameRatesFor(width, height).getUpper().intValue());
    }

    private static String state(int state) {
        return state == BluetoothAdapter.STATE_CONNECTED ? "connected" : "not connected (" + state + ")";
    }

    private static void line(StringBuilder out, String label, String value) {
        out.append(String.format("%-11s", label)).append(value).append('\n');
    }

    /** First line of a system file starting with prefix, or "?" when it cannot be read. */
    private static String firstLine(String path, String prefix) {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.startsWith(prefix)) return line.replaceAll("\\s+", " ");
            }
        } catch (Exception ignored) {
            // Blocked by the system: reported as unknown.
        }
        return "?";
    }
}
