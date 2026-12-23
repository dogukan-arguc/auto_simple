package io.github.autosimple;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Hardware H.264 decoding straight to the screen. Pictures never pass through app memory. */
final class Video {
    static final int WIDTH = 800;
    static final int HEIGHT = 480;
    private static final String MIME = "video/avc";
    private static final int INPUT_WAIT_US = 10_000;
    private static final int INPUT_TRIES = 50;

    private final Stats stats;
    private Surface surface;
    private MediaCodec codec;
    private Output output;
    private byte[] config;
    private boolean needsKeyframe = true;

    Video(Stats stats) { this.stats = stats; }

    /** Null when the surface is going away: the decoder is released before this returns. */
    synchronized void setSurface(Surface newSurface) {
        release();
        surface = newSurface;
    }

    /** SPS and PPS. Android Auto sends them again whenever it restarts the stream. */
    synchronized void configure(ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        if (codec != null && !Arrays.equals(bytes, config)) release();
        config = bytes;
    }

    /** Returns false when the decoder failed and the phone must send a new keyframe. */
    synchronized boolean decode(ByteBuffer frame) {
        stats.framesReceived++;
        if (surface == null || config == null) {
            stats.framesDropped++;
            return true;
        }
        try {
            if (output != null && output.failed) throw new IllegalStateException("decoder output failed");
            if (codec == null) start();
            if (needsKeyframe && !isKeyframe(frame)) {
                stats.framesDropped++;
                return true;
            }
            for (int i = 0; i < INPUT_TRIES && !output.failed; i++) {
                int index = codec.dequeueInputBuffer(INPUT_WAIT_US);
                if (index < 0) continue;
                ByteBuffer input = codec.getInputBuffer(index);
                int size = frame.remaining();
                input.clear();
                input.put(frame);
                codec.queueInputBuffer(index, 0, size, SystemClock.elapsedRealtimeNanos() / 1000, 0);
                needsKeyframe = false;
                return true;
            }
            throw new IllegalStateException("decoder input stalled");
        } catch (Exception e) {
            // MediaCodec reports hardware faults as assorted runtime exceptions; all need a fresh codec.
            stats.framesDropped++;
            stats.decoderRestarts++;
            release();
            return false;
        }
    }

    synchronized void release() {
        needsKeyframe = true;
        if (output != null) output.finish();
        output = null;
        if (codec != null) codec.release();
        codec = null;
    }

    private void start() throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MIME, WIDTH, HEIGHT);
        int pps = nextNal(config, 4);
        while (pps < config.length && (config[pps + 4] & 0x1F) != 8) pps = nextNal(config, pps + 4);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(Arrays.copyOfRange(config, 0, pps)));
        if (pps < config.length) {
            format.setByteBuffer("csd-1", ByteBuffer.wrap(Arrays.copyOfRange(config, pps, config.length)));
        }
        codec = MediaCodec.createDecoderByType(MIME);
        codec.configure(format, surface, null, 0);
        codec.start();
        stats.decoder = codec.getName();
        output = new Output(codec, stats);
        output.start();
    }

    /** Start of the next 00 00 00 01 unit at or after from, or the array length. */
    private static int nextNal(byte[] data, int from) {
        for (int i = from; i + 4 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) return i;
        }
        return data.length;
    }

    /** Looks at the first picture slice: type 5 is a keyframe, type 1 is not. */
    private static boolean isKeyframe(ByteBuffer frame) {
        for (int i = frame.position(); i + 3 < frame.limit(); i++) {
            if (frame.get(i) == 0 && frame.get(i + 1) == 0 && frame.get(i + 2) == 1) {
                int type = frame.get(i + 3) & 0x1F;
                if (type == 5) return true;
                if (type == 1) return false;
            }
        }
        return false;
    }

    /** Shows decoded frames. When several are ready only the newest is drawn, so delay cannot build up. */
    private static final class Output extends Thread {
        private final MediaCodec codec;
        private final Stats stats;
        private volatile boolean running = true;
        volatile boolean failed;

        Output(MediaCodec codec, Stats stats) {
            super("aa-video-out");
            this.codec = codec;
            this.stats = stats;
        }

        @Override
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (running) {
                    int index = codec.dequeueOutputBuffer(info, 100_000);
                    if (index < 0) continue;
                    long queuedUs = info.presentationTimeUs;
                    for (int next; (next = codec.dequeueOutputBuffer(info, 0)) >= 0; index = next) {
                        codec.releaseOutputBuffer(index, false);
                        stats.framesSkipped++;
                        queuedUs = info.presentationTimeUs;
                    }
                    codec.releaseOutputBuffer(index, true);
                    long decodeUs = SystemClock.elapsedRealtimeNanos() / 1000 - queuedUs;
                    stats.framesShown++;
                    stats.decodeTotalUs += decodeUs;
                    if (decodeUs > stats.decodeMaxUs) stats.decodeMaxUs = decodeUs;
                }
            } catch (IllegalStateException e) {
                failed = true;
            }
        }

        void finish() {
            running = false;
            boolean interrupted = false;
            while (isAlive()) {
                try {
                    join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
