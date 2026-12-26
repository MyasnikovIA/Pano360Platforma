package ru.miacomsoft.parorama;

/**
 * One live video or audio packet together with its device timestamp.
 * Video packets carry the H.264 access unit in Annex-B form; audio packets
 * carry one AAC frame in ADTS form.
 */
final class LivePacket {
    final boolean video;
    final boolean keyframe;
    final byte[] payload;
    final byte[] config;
    final long timestampMs;

    private LivePacket(boolean video, boolean keyframe, byte[] payload,
                       byte[] config, long timestampMs) {
        this.video = video;
        this.keyframe = keyframe;
        this.payload = payload;
        this.config = config;
        this.timestampMs = timestampMs;
    }

    static LivePacket video(boolean keyframe, byte[] payload, byte[] config,
                            long timestampMs) {
        return new LivePacket(true, keyframe, payload, config, timestampMs);
    }

    static LivePacket audio(byte[] payload, long timestampMs) {
        return new LivePacket(false, false, payload, null, timestampMs);
    }
}
