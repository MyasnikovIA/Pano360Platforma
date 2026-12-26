package ru.miacomsoft.parorama;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Minimal live FLV muxer for H.264 (Annex-B) and AAC (ADTS) coming from the
 * camera device.  FLV is supported directly by VLC, so one HTTP URL can carry
 * both video and sound, while another URL can serve video only.
 */
final class FlvLiveMuxer {
    private final OutputStream output;
    private final boolean withAudio;
    private boolean headerWritten;
    private boolean videoHeaderWritten;
    private boolean audioHeaderWritten;
    private byte[] avcConfig;
    private byte[] audioConfig;
    private long baseTimestamp = -1L;
    private int lastTimestamp;

    FlvLiveMuxer(OutputStream output, boolean withAudio) {
        this.output = output;
        this.withAudio = withAudio;
    }

    void writeHeader() throws IOException {
        if (headerWritten) {
            return;
        }
        headerWritten = true;
        output.write('F');
        output.write('L');
        output.write('V');
        output.write(1);
        output.write(withAudio ? 0x05 : 0x01);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(9);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(0);
        output.flush();
    }

    void onVideo(boolean keyframe, byte[] payload, byte[] config, long timestampMs)
            throws IOException {
        if (!headerWritten) {
            writeHeader();
        }
        long now = timestampMs > 0 ? timestampMs : System.currentTimeMillis();
        if (baseTimestamp < 0) {
            baseTimestamp = now;
        }
        if (!videoHeaderWritten) {
            if (!keyframe) {
                return;
            }
            byte[] sps = H264AnnexB.findNal(config != null && H264AnnexB.hasParameterSets(config)
                    ? config : payload, 7);
            byte[] pps = H264AnnexB.findNal(config != null && H264AnnexB.hasParameterSets(config)
                    ? config : payload, 8);
            avcConfig = H264AnnexB.avcConfigurationRecord(sps, pps);
            if (avcConfig == null) {
                return;
            }
            byte[] sequence = new byte[5 + avcConfig.length];
            sequence[0] = 0x17;
            sequence[1] = 0x00;
            System.arraycopy(avcConfig, 0, sequence, 5, avcConfig.length);
            writeTag(9, 0, sequence);
            videoHeaderWritten = true;
        }
        byte[] avcc = H264AnnexB.avccFromAccessUnit(payload);
        if (avcc == null) {
            return;
        }
        byte[] tag = new byte[5 + avcc.length];
        tag[0] = (byte) (keyframe ? 0x17 : 0x27);
        tag[1] = 0x01;
        System.arraycopy(avcc, 0, tag, 5, avcc.length);
        writeTag(9, relativeTimestamp(now), tag);
    }

    void onAudio(byte[] adts, long timestampMs) throws IOException {
        if (!withAudio || adts == null || adts.length < 7) {
            return;
        }
        if (!headerWritten) {
            writeHeader();
        }
        long now = timestampMs > 0 ? timestampMs : System.currentTimeMillis();
        if (baseTimestamp < 0) {
            baseTimestamp = now;
        }
        byte[] raw = H264AnnexB.rawAdtsFrame(adts);
        if (raw == null) {
            return;
        }
        if (!audioHeaderWritten) {
            audioConfig = H264AnnexB.audioSpecificConfig(adts);
            if (audioConfig == null) {
                return;
            }
            byte[] sequence = new byte[2 + audioConfig.length];
            sequence[0] = (byte) 0xAE;
            sequence[1] = 0x00;
            System.arraycopy(audioConfig, 0, sequence, 2, audioConfig.length);
            writeTag(8, 0, sequence);
            audioHeaderWritten = true;
        }
        byte[] tag = new byte[2 + raw.length];
        tag[0] = (byte) 0xAE;
        tag[1] = 0x01;
        System.arraycopy(raw, 0, tag, 2, raw.length);
        writeTag(8, relativeTimestamp(now), tag);
    }

    private int relativeTimestamp(long timestampMs) {
        long relative = timestampMs - baseTimestamp;
        if (relative < 0) {
            relative = 0;
        }
        if (relative < lastTimestamp) {
            relative = lastTimestamp;
        }
        int result = (int) Math.min(Integer.MAX_VALUE, relative);
        lastTimestamp = result;
        return result;
    }

    private void writeTag(int type, int timestamp, byte[] data) throws IOException {
        int size = data.length;
        output.write(type & 0xFF);
        output.write((size >>> 16) & 0xFF);
        output.write((size >>> 8) & 0xFF);
        output.write(size & 0xFF);
        // FLV stores the lower 24 bits of the timestamp big-endian, followed
        // by the extended (high) byte. The previous little-endian order made
        // VLC/ffmpeg see large, out-of-order DTS values.
        output.write((timestamp >>> 16) & 0xFF);
        output.write((timestamp >>> 8) & 0xFF);
        output.write(timestamp & 0xFF);
        output.write((timestamp >>> 24) & 0xFF);
        output.write(0);
        output.write(0);
        output.write(0);
        output.write(data);
        int previousSize = 11 + size;
        output.write((previousSize >>> 24) & 0xFF);
        output.write((previousSize >>> 16) & 0xFF);
        output.write((previousSize >>> 8) & 0xFF);
        output.write(previousSize & 0xFF);
        output.flush();
    }
}
