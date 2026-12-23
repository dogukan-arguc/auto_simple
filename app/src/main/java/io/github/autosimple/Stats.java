package io.github.autosimple;

import android.os.Process;
import android.os.SystemClock;
import java.util.Locale;

/** Counters for one session. Shown only after it ends, so measuring costs nothing on screen. */
final class Stats {
    volatile String cipher = "?";
    volatile String decoder = "?";
    volatile long bytesReceived;
    volatile int framesReceived;
    volatile int framesShown;
    volatile int framesSkipped;
    volatile int framesDropped;
    volatile int decoderRestarts;
    volatile long decodeTotalUs;
    volatile long decodeMaxUs;
    private final long startMs = SystemClock.elapsedRealtime();
    private final long startCpuMs = Process.getElapsedCpuTime();

    String summary() {
        long ms = Math.max(1, SystemClock.elapsedRealtime() - startMs);
        return String.format(Locale.US,
                "Last session: %d s\n"
                        + "Frames: %d received, %d shown, %d skipped, %d dropped\n"
                        + "Average: %.1f fps, %.2f Mbps\n"
                        + "Decode time: %.0f ms average, %.0f ms worst\n"
                        + "App CPU: %.0f%% of one core (of %d)\n"
                        + "Decoder: %s, restarts %d\nCipher: %s",
                ms / 1000, framesReceived, framesShown, framesSkipped, framesDropped,
                framesShown * 1000.0 / ms, bytesReceived * 8.0 / 1000 / ms,
                decodeTotalUs / 1000.0 / Math.max(1, framesShown), decodeMaxUs / 1000.0,
                (Process.getElapsedCpuTime() - startCpuMs) * 100.0 / ms,
                Runtime.getRuntime().availableProcessors(), decoder, decoderRestarts, cipher);
    }
}
