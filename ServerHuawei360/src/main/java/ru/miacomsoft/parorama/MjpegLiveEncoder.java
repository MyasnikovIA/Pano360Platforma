package ru.miacomsoft.parorama;

import org.jcodec.codecs.h264.H264Decoder;
import org.jcodec.common.model.ColorSpace;
import org.jcodec.common.model.Picture;
import org.jcodec.scale.AWTUtil;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Decodes the camera's H.264 access units with pure-Java JCodec and encodes
 * periodic JPEG frames for the MJPEG endpoint.
 */
final class MjpegLiveEncoder {
    private final int width;
    private final int height;
    private H264Decoder decoder;
    private Picture output;
    private byte[] lastConfig;
    private long lastJpegAt;

    MjpegLiveEncoder(int width, int height) {
        this.width = width;
        this.height = height;
    }

    byte[] encode(boolean keyframe, byte[] payload, byte[] config) {
        if (width <= 0 || height <= 0 || payload == null || payload.length == 0) {
            return null;
        }
        if (decoder == null) {
            decoder = new H264Decoder();
            output = Picture.create(width, height, ColorSpace.YUV420J);
        }
        byte[] frame = payload;
        if (keyframe && config != null && config.length > 0
                && !H264AnnexB.hasParameterSets(payload)) {
            ByteArrayOutputStream joined = new ByteArrayOutputStream(
                    config.length + payload.length);
            joined.write(config, 0, config.length);
            joined.write(payload, 0, payload.length);
            frame = joined.toByteArray();
        }
        Picture picture;
        try {
            picture = decoder.decodeFrame(ByteBuffer.wrap(frame), output.getData());
        } catch (Throwable t) {
            decoder = null;
            output = null;
            return null;
        }
        if (picture == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        // MJPEG is intentionally throttled (about 8 frames per second);
        // decoding still happens for every frame to keep H.264 references.
        if (now - lastJpegAt < 120L) {
            return null;
        }
        lastJpegAt = now;
        try {
            BufferedImage image = AWTUtil.toBufferedImage(picture);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);
            ImageIO.write(image, "jpg", jpeg);
            return jpeg.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
