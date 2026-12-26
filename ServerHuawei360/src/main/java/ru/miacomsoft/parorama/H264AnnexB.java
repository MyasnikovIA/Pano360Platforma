package ru.miacomsoft.parorama;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Small Annex-B helpers for the live FLV/MJPEG endpoints.  The device already
 * emits Annex-B access units with SPS/PPS on keyframes.
 */
final class H264AnnexB {
    private H264AnnexB() {
    }

    static List<byte[]> nals(byte[] data) {
        List<byte[]> result = new ArrayList<>();
        if (data == null || data.length < 4) {
            return result;
        }
        int index = 0;
        int nalStart = -1;
        while (index + 3 < data.length) {
            int startCode = -1;
            int prefix = 0;
            if (data[index] == 0 && data[index + 1] == 0 && data[index + 2] == 1) {
                startCode = index + 3;
                prefix = 3;
            } else if (index + 4 < data.length && data[index] == 0
                    && data[index + 1] == 0 && data[index + 2] == 0
                    && data[index + 3] == 1) {
                startCode = index + 4;
                prefix = 4;
            }
            if (startCode < 0) {
                index++;
                continue;
            }
            if (nalStart >= 0) {
                int nalEnd = index;
                while (nalEnd > nalStart && data[nalEnd - 1] == 0) {
                    nalEnd--;
                }
                if (nalEnd > nalStart) {
                    byte[] nal = new byte[nalEnd - nalStart];
                    System.arraycopy(data, nalStart, nal, 0, nal.length);
                    result.add(nal);
                }
            }
            nalStart = startCode;
            index = startCode;
        }
        if (nalStart >= 0 && nalStart < data.length) {
            int nalEnd = data.length;
            while (nalEnd > nalStart && data[nalEnd - 1] == 0) {
                nalEnd--;
            }
            if (nalEnd > nalStart) {
                byte[] nal = new byte[nalEnd - nalStart];
                System.arraycopy(data, nalStart, nal, 0, nal.length);
                result.add(nal);
            }
        }
        return result;
    }

    static byte[] findNal(byte[] data, int type) {
        for (byte[] nal : nals(data)) {
            if (nal.length > 0 && (nal[0] & 0x1F) == type) {
                return nal;
            }
        }
        return null;
    }

    static boolean hasParameterSets(byte[] data) {
        boolean sps = false;
        boolean pps = false;
        for (byte[] nal : nals(data)) {
            if (nal.length == 0) {
                continue;
            }
            int type = nal[0] & 0x1F;
            if (type == 7) {
                sps = true;
            } else if (type == 8) {
                pps = true;
            }
        }
        return sps && pps;
    }

    /**
     * AVCDecoderConfigurationRecord (the FLV/MP4 AVC sequence header).
     */
    static byte[] avcConfigurationRecord(byte[] sps, byte[] pps) {
        if (sps == null || pps == null || sps.length < 4 || pps.length == 0) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(32 + sps.length + pps.length);
        out.write(1);
        out.write(sps[1] & 0xFF);
        out.write(sps[2] & 0xFF);
        out.write(sps[3] & 0xFF);
        out.write(0xFF);
        out.write(0xE1);
        writeShort(out, sps.length);
        out.write(sps, 0, sps.length);
        out.write(1);
        writeShort(out, pps.length);
        out.write(pps, 0, pps.length);
        int profile = sps[1] & 0xFF;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            out.write(0xFC | 1);
            out.write(0xF8);
            out.write(0xF8);
            out.write(0);
        }
        return out.toByteArray();
    }

    /**
     * Converts an Annex-B access unit to the AVCC length-prefixed form used
     * inside FLV video tags.  Parameter sets and access-unit delimiters are
     * omitted because they are sent in the FLV AVC sequence header.
     */
    static byte[] avccFromAccessUnit(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] nal : nals(data)) {
            if (nal.length == 0) {
                continue;
            }
            int type = nal[0] & 0x1F;
            if (type == 7 || type == 8 || type == 9) {
                continue;
            }
            writeInt(out, nal.length);
            out.write(nal, 0, nal.length);
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    /**
     * Returns the raw AAC payload without the seven-byte ADTS header.
     */
    static byte[] rawAdtsFrame(byte[] adts) {
        if (adts == null || adts.length < 7) {
            return null;
        }
        int protectedAbsent = adts[1] & 0x01;
        int headerLength = protectedAbsent == 1 ? 7 : 9;
        int frameLength = ((adts[3] & 0x03) << 11)
                | ((adts[4] & 0xFF) << 3)
                | ((adts[5] & 0xE0) >> 5);
        int end = Math.min(adts.length, frameLength > headerLength ? frameLength : adts.length);
        if (end <= headerLength) {
            return null;
        }
        byte[] raw = new byte[end - headerLength];
        System.arraycopy(adts, headerLength, raw, 0, raw.length);
        return raw;
    }

    /**
     * AudioSpecificConfig for AAC-LC (camera sends 44.1 kHz mono ADTS).
     */
    static byte[] audioSpecificConfig(byte[] adts) {
        if (adts == null || adts.length < 4) {
            return null;
        }
        int objectType = ((adts[2] & 0xC0) >> 6) + 1;
        int frequencyIndex = (adts[2] & 0x3C) >> 2;
        int channelConfig = ((adts[2] & 0x01) << 2) | ((adts[3] & 0xC0) >> 6);
        if (channelConfig == 0) {
            channelConfig = 1;
        }
        int bits = ((objectType & 0x1F) << 11)
                | ((frequencyIndex & 0x0F) << 7)
                | ((channelConfig & 0x0F) << 3);
        return new byte[]{(byte) ((bits >>> 8) & 0xFF), (byte) (bits & 0xFF)};
    }

    private static void writeShort(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }
}
