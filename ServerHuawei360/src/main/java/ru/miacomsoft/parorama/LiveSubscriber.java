package ru.miacomsoft.parorama;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Per-connection live-stream queue.  The stream starts at the first video
 * keyframe, so a late VLC/ffmpeg client does not receive a broken H.264
 * sequence.  Audio received before that keyframe is ignored.
 */
final class LiveSubscriber {
    final boolean wantAudio;
    private final LinkedBlockingQueue<LivePacket> queue = new LinkedBlockingQueue<>(512);
    private volatile boolean started;
    private volatile boolean closed;

    LiveSubscriber(boolean wantAudio) {
        this.wantAudio = wantAudio;
    }

    void onVideo(boolean keyframe, byte[] payload, byte[] config, long timestampMs) {
        if (closed) {
            return;
        }
        if (!started) {
            if (!keyframe) {
                return;
            }
            started = true;
        }
        if (!queue.offer(LivePacket.video(keyframe, payload, config, timestampMs))) {
            close();
        }
    }

    void onAudio(byte[] payload, long timestampMs) {
        if (closed || !wantAudio || !started) {
            return;
        }
        if (!queue.offer(LivePacket.audio(payload, timestampMs))) {
            close();
        }
    }

    LivePacket poll() throws InterruptedException {
        return queue.poll(250, TimeUnit.MILLISECONDS);
    }

    boolean isClosed() {
        return closed;
    }

    void close() {
        closed = true;
        queue.clear();
    }
}
