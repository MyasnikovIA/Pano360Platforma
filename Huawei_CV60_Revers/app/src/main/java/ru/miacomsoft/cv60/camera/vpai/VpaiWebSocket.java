package ru.miacomsoft.cv60.camera.vpai;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small WebSocket client sufficient for the VIA VPai camera.
 *
 * <p>The camera runs its WebSocket servers on loopback ports created by the
 * TCP2USB bridge.  Only ws:// (no TLS) and text/binary frames are needed.  The
 * implementation supports masking, fragmented messages, ping/pong and close
 * frames.</p>
 */
final class VpaiWebSocket implements Closeable {
    public interface Listener {
        void onOpen(VpaiWebSocket socket);

        void onText(String text);

        void onBinary(byte[] data);

        void onClosed(String reason);
    }

    private static final int MAX_MESSAGE_SIZE = 64 * 1024 * 1024;

    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private final String name;
    private final Listener listener;
    private final Object sendLock = new Object();
    private final Random random = new Random();
    private final AtomicBoolean closedNotified = new AtomicBoolean(false);
    private volatile boolean open;
    private volatile boolean closeRequested;

    private VpaiWebSocket(Socket socket, InputStream input, OutputStream output,
                          String name, Listener listener) {
        this.socket = socket;
        this.input = input;
        this.output = output;
        this.name = name;
        this.listener = listener;
    }

    static VpaiWebSocket connect(String host, int port, String path, String name,
                                 Listener listener, int connectTimeoutMs)
            throws IOException {
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        socket.setSoTimeout(connectTimeoutMs);
        InputStream input = new BufferedInputStream(socket.getInputStream());
        OutputStream output = socket.getOutputStream();
        byte[] nonce = new byte[16];
        new Random().nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        output.write(request.getBytes(StandardCharsets.ISO_8859_1));
        output.flush();
        String statusLine = readHeaderLine(input);
        if (statusLine == null || !statusLine.contains(" 101 ")) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            throw new IOException(name + ": WebSocket handshake failed: " + statusLine);
        }
        String line;
        while ((line = readHeaderLine(input)) != null && !line.isEmpty()) {
            // Headers are intentionally ignored; the camera's local server is
            // trusted and the accept value is not needed by this client.
        }
        socket.setSoTimeout(0);
        VpaiWebSocket webSocket = new VpaiWebSocket(socket, input, output, name, listener);
        webSocket.open = true;
        webSocket.startReader();
        return webSocket;
    }

    private void startReader() {
        Thread thread = new Thread(this::readLoop, "vpai-ws-" + name);
        thread.setDaemon(true);
        thread.start();
    }

    boolean isOpen() {
        return open;
    }

    void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    void sendBinary(byte[] data) throws IOException {
        sendFrame(0x2, data);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (closeRequested || !open) {
                throw new IOException(name + ": WebSocket is not open");
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            int length = payload.length;
            ByteArrayOutputStream frame = new ByteArrayOutputStream(length + 14);
            frame.write(0x80 | (opcode & 0x0F));
            if (length <= 125) {
                frame.write(0x80 | length);
            } else if (length <= 65535) {
                frame.write(0x80 | 126);
                frame.write((length >> 8) & 0xFF);
                frame.write(length & 0xFF);
            } else {
                frame.write(0x80 | 127);
                long longLength = length;
                for (int i = 7; i >= 0; i--) {
                    frame.write((int) ((longLength >> (i * 8)) & 0xFF));
                }
            }
            frame.write(mask, 0, 4);
            byte[] masked = new byte[length];
            for (int i = 0; i < length; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            frame.write(masked, 0, masked.length);
            output.write(frame.toByteArray());
            output.flush();
        }
    }

    private void readLoop() {
        open = true;
        try {
            listener.onOpen(this);
            ByteArrayOutputStream fragments = null;
            int messageOpcode = 0;
            while (!closeRequested) {
                Frame frame = readFrame();
                if (frame == null) {
                    break;
                }
                if (frame.opcode == 0x8) {
                    try {
                        if (open) {
                            sendFrameUnchecked(0x8, new byte[]{0x03, (byte) 0xE8});
                        }
                    } catch (IOException ignored) {
                    }
                    break;
                }
                if (frame.opcode == 0x9) {
                    try {
                        sendFrameUnchecked(0xA, frame.payload);
                    } catch (IOException ignored) {
                    }
                    continue;
                }
                if (frame.opcode == 0xA) {
                    continue;
                }
                if (frame.opcode == 0x1 || frame.opcode == 0x2) {
                    if (fragments != null) {
                        fragments = null;
                    }
                    if (frame.fin) {
                        deliver(frame.opcode, frame.payload);
                    } else {
                        fragments = new ByteArrayOutputStream();
                        fragments.write(frame.payload);
                        messageOpcode = frame.opcode;
                    }
                } else if (frame.opcode == 0x0) {
                    if (fragments == null) {
                        continue;
                    }
                    if (fragments.size() + frame.payload.length > MAX_MESSAGE_SIZE) {
                        throw new IOException(name + ": WebSocket message too large");
                    }
                    fragments.write(frame.payload);
                    if (frame.fin) {
                        deliver(messageOpcode, fragments.toByteArray());
                        fragments = null;
                    }
                }
            }
        } catch (Exception e) {
            if (!closeRequested) {
                android.util.Log.w("CV60-VpaiWS", name + " read error: " + e.getMessage());
            }
        } finally {
            open = false;
            closeSocketQuietly();
            notifyClosed("eof");
        }
    }

    private void sendFrameUnchecked(int opcode, byte[] payload) throws IOException {
        // Control frames are allowed while the connection is closing.  They
        // are written directly here to avoid sendFrame's closeRequested guard.
        synchronized (sendLock) {
            if (socket.isClosed()) {
                return;
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
            frame.write(0x80 | (opcode & 0x0F));
            if (payload.length <= 125) {
                frame.write(0x80 | payload.length);
            } else {
                frame.write(0x80 | 126);
                frame.write((payload.length >> 8) & 0xFF);
                frame.write(payload.length & 0xFF);
            }
            frame.write(mask, 0, 4);
            for (int i = 0; i < payload.length; i++) {
                frame.write(payload[i] ^ mask[i & 3]);
            }
            output.write(frame.toByteArray());
            output.flush();
        }
    }

    private void deliver(int opcode, byte[] payload) {
        if (opcode == 0x1) {
            listener.onText(new String(payload, StandardCharsets.UTF_8));
        } else if (opcode == 0x2) {
            listener.onBinary(payload);
        }
    }

    private Frame readFrame() throws IOException {
        int b0 = input.read();
        if (b0 < 0) {
            return null;
        }
        int b1 = input.read();
        if (b1 < 0) {
            return null;
        }
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long length = b1 & 0x7F;
        if (length == 126) {
            length = ((long) readByte() << 8) | readByte();
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                length = (length << 8) | readByte();
            }
        }
        if (length < 0 || length > MAX_MESSAGE_SIZE) {
            throw new IOException(name + ": invalid WebSocket frame length " + length);
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(mask, 0, 4);
        }
        byte[] payload = new byte[(int) length];
        readFully(payload, 0, payload.length);
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new Frame(fin, opcode, payload);
    }

    private int readByte() throws IOException {
        int value = input.read();
        if (value < 0) {
            throw new EOFException(name + ": WebSocket ended");
        }
        return value;
    }

    private void readFully(byte[] buffer, int offset, int length) throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int read = input.read(buffer, offset, remaining);
            if (read < 0) {
                throw new EOFException(name + ": WebSocket ended");
            }
            offset += read;
            remaining -= read;
        }
    }

    @Override
    public void close() {
        closeRequested = true;
        open = false;
        try {
            sendFrameUnchecked(0x8, new byte[]{0x03, (byte) 0xE8});
        } catch (IOException ignored) {
        }
        closeSocketQuietly();
        notifyClosed("closed");
    }

    private void closeSocketQuietly() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private void notifyClosed(String reason) {
        if (closedNotified.compareAndSet(false, true)) {
            listener.onClosed(reason);
        }
    }

    private static String readHeaderLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value < 0) {
                return line.size() == 0 ? null
                        : new String(line.toByteArray(), StandardCharsets.ISO_8859_1);
            }
            if (value == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') {
                    length--;
                }
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            line.write(value);
        }
    }

    private static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }
    }
}
