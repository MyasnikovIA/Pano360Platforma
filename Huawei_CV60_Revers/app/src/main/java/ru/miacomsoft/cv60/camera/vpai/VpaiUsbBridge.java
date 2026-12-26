package ru.miacomsoft.cv60.camera.vpai;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TCP2USB bridge for the VIA VPai gadget (USB 0525:a4a0).
 *
 * <p>This is a focused port of the {@code com.a} classes from the decompiled
 * VPai app.  The gadget exposes one vendor interface with bulk IN/OUT
 * endpoints and multiplexes ordinary TCP connections over it using
 * 12-byte headers (magic AC BD 83 03 00).  A local TCP listener is created
 * for each camera port; the camera's WebSocket servers (8720 media, 8721
 * control) are then reached through those local listeners.</p>
 */
public final class VpaiUsbBridge implements Closeable {
    private static final String TAG = "CV60-VpaiUSB";

    private static final byte[] MAGIC = {(byte) 0xAC, (byte) 0xBD, (byte) 0x83, 0x03, 0x00};
    private static final int MAX_HEADER_DATA = 16384;
    private static final int BULK_BUFFER = 16384;
    private static final int LOCAL_DATA_CHUNK = 4084;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int USB_WRITE_TIMEOUT_MS = 10000;
    private static final int USB_READ_TIMEOUT_MS = 1000;

    private final UsbManager usbManager;
    private final Object stateLock = new Object();
    private final Object usbWriteLock = new Object();
    private final Map<Integer, ServerSocket> portServers = new HashMap<>();
    private final Map<Integer, LocalConnection> connections = new ConcurrentHashMap<>();
    private final Map<Integer, IntReply> connectReplies = new ConcurrentHashMap<>();
    // Unique ids avoid colliding with stale connections left in the camera
    // after an app force-stop/restart.  The old Java app used local ephemeral
    // ports for exactly this reason; the camera treats the id as opaque.
    private final AtomicInteger nextConnectionId = new AtomicInteger(
            (int) ((System.nanoTime() & 0x7FFFFFFFL) | 1L));

    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface usbInterface;
    private UsbEndpoint bulkIn;
    private UsbEndpoint bulkOut;
    private Thread readerThread;
    private volatile boolean running;
    private volatile String pid;
    private volatile String lastError;

    public VpaiUsbBridge(Context context) {
        this.usbManager = (UsbManager) context.getApplicationContext()
                .getSystemService(Context.USB_SERVICE);
    }

    public synchronized void open(UsbDevice target) throws IOException {
        if (running) {
            return;
        }
        if (target == null || usbManager == null) {
            throw new IOException("USB manager/device is unavailable");
        }
        if (!usbManager.hasPermission(target)) {
            throw new IOException("USB permission is not granted");
        }
        if (!findInterface(target)) {
            throw new IOException("VPai vendor interface/endpoints not found");
        }
        UsbDeviceConnection opened = usbManager.openDevice(target);
        if (opened == null) {
            throw new IOException("UsbManager.openDevice() returned null");
        }
        if (!opened.claimInterface(usbInterface, true)) {
            opened.close();
            throw new IOException("claimInterface() failed");
        }
        this.device = target;
        this.connection = opened;
        this.pid = null;
        this.lastError = null;
        this.running = true;

        readerThread = new Thread(this::readLoop, "vpai-usb-read");
        readerThread.setDaemon(true);
        readerThread.start();

        // The current VPai firmware accepts TCP2USB CONNECT directly.  Its
        // older Java application sent an optional type-1 snoop here, but the
        // WebUSB implementation and current firmware do not require it; the
        // snoop reply can be absent and must not delay opening the camera.
    }

    private boolean findInterface(UsbDevice target) {
        for (int i = 0; i < target.getInterfaceCount(); i++) {
            UsbInterface candidate = target.getInterface(i);
            UsbEndpoint in = null;
            UsbEndpoint out = null;
            for (int e = 0; e < candidate.getEndpointCount(); e++) {
                UsbEndpoint endpoint = candidate.getEndpoint(e);
                if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    continue;
                }
                if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) {
                    in = endpoint;
                } else if (endpoint.getDirection() == UsbConstants.USB_DIR_OUT) {
                    out = endpoint;
                }
            }
            if (in != null && out != null) {
                usbInterface = candidate;
                bulkIn = in;
                bulkOut = out;
                return true;
            }
        }
        return false;
    }

    public boolean isRunning() {
        return running;
    }

    public String getPid() {
        return pid;
    }

    public String getLastError() {
        return lastError;
    }

    /**
     * Maps a camera TCP port to a loopback listener on this Android device.
     * Multiple connections to the returned local port are multiplexed to the
     * camera port.
     */
    public int mapPort(int cameraPort) throws IOException {
        synchronized (stateLock) {
            if (!running) {
                throw new IOException("TCP2USB bridge is not running");
            }
            ServerSocket existing = portServers.get(cameraPort);
            if (existing != null && !existing.isClosed()) {
                return existing.getLocalPort();
            }
            ServerSocket server = new ServerSocket(0, 20,
                    InetAddress.getByName("127.0.0.1"));
            portServers.put(cameraPort, server);
            Thread acceptThread = new Thread(() -> acceptLoop(server, cameraPort),
                    "vpai-tcp-listen-" + cameraPort);
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "camera port " + cameraPort + " -> local port " + server.getLocalPort());
            return server.getLocalPort();
        }
    }

    private void acceptLoop(ServerSocket server, int cameraPort) {
        while (running && !server.isClosed()) {
            try {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                client.setKeepAlive(true);
                int id = nextConnectionId.getAndIncrement();
                if (id <= 0) {
                    id = nextConnectionId.getAndIncrement();
                }
                LocalConnection existing = connections.get(id);
                if (existing != null) {
                    existing.close(true);
                }
                LocalConnection local = new LocalConnection(client, id, cameraPort);
                LocalConnection previous = connections.put(id, local);
                if (previous != null) {
                    previous.close(true);
                }
                Thread thread = new Thread(local::start, "vpai-tcp-connect-" + id);
                thread.setDaemon(true);
                thread.start();
            } catch (IOException e) {
                if (running && !server.isClosed()) {
                    Log.w(TAG, "accept failed on camera port " + cameraPort + ": "
                            + e.getMessage());
                }
                if (!running || server.isClosed()) {
                    return;
                }
            }
        }
    }

    private void readLoop() {
        byte[] chunk = new byte[BULK_BUFFER];
        PacketBuffer buffer = new PacketBuffer();
        long lastData = System.currentTimeMillis();
        while (running && connection != null) {
            int read;
            try {
                read = connection.bulkTransfer(bulkIn, chunk, chunk.length,
                        USB_READ_TIMEOUT_MS);
            } catch (RuntimeException e) {
                lastError = "bulk IN: " + e.getMessage();
                Log.w(TAG, lastError);
                break;
            }
            if (!running) {
                break;
            }
            if (read > 0) {
                lastData = System.currentTimeMillis();
                buffer.append(chunk, read);
                try {
                    processPackets(buffer);
                } catch (Exception e) {
                    Log.w(TAG, "packet dispatch failed: " + e.getMessage());
                }
            } else if (System.currentTimeMillis() - lastData > 3000) {
                // Detect unplug even when the activity/service receiver was
                // not able to stop the session immediately.
                UsbDevice current = device;
                if (current != null && !usbManager.getDeviceList()
                        .containsKey(current.getDeviceName())) {
                    lastError = "VPai USB device was detached";
                    Log.w(TAG, lastError);
                    break;
                }
                lastData = System.currentTimeMillis();
            }
        }
        if (running) {
            Log.w(TAG, "TCP2USB reader stopped: " + lastError);
        }
        close();
    }

    private void processPackets(PacketBuffer buffer) {
        while (true) {
            int magic = buffer.findMagic();
            if (magic < 0) {
                buffer.dropToEnd();
                return;
            }
            if (magic > 0) {
                buffer.consume(magic);
            }
            if (buffer.size() < 12) {
                return;
            }
            int bodyLength = buffer.u16(6);
            if (bodyLength < 0 || bodyLength > MAX_HEADER_DATA) {
                buffer.consume(1);
                continue;
            }
            int total = 12 + bodyLength;
            if (buffer.size() < total) {
                return;
            }
            int type = buffer.u8(5);
            int socketId = buffer.i32(8);
            byte[] payload = buffer.slice(12, bodyLength);
            buffer.consume(total);
            dispatch(type, socketId, payload);
        }
    }

    private void dispatch(int type, int socketId, byte[] payload) {
        switch (type) {
            case 2: {
                String value = new String(payload, StandardCharsets.UTF_8);
                int nul = value.indexOf('\0');
                if (nul >= 0) {
                    value = value.substring(0, nul);
                }
                pid = value.trim();
                break;
            }
            case 10: {
                // A camera-initiated TCP connection.  The reverse direction is
                // not needed for the WebSocket/browser connection, but reply
                // with a failure instead of leaving the camera waiting.
                Log.d(TAG, "camera initiated connection id=" + socketId
                        + " payload=" + payload.length);
                break;
            }
            case 11: {
                IntReply reply = connectReplies.remove(socketId);
                if (reply != null) {
                    reply.complete(payload.length >= 4 ? littleInt(payload, 0) : 0);
                }
                break;
            }
            case 20: {
                LocalConnection local = connections.get(socketId);
                if (local != null) {
                    local.writeFromCamera(payload);
                }
                break;
            }
            case 21: {
                LocalConnection local = connections.get(socketId);
                if (local != null && payload.length >= 4) {
                    local.setPaused(littleInt(payload, 0) != 0);
                }
                break;
            }
            case 30: {
                LocalConnection local = connections.remove(socketId);
                if (local != null) {
                    local.close(false);
                }
                break;
            }
            default:
                break;
        }
    }

    void sendData(int socketId, byte[] data, int length) throws IOException {
        byte[] packet = new byte[12 + length];
        // Host->camera data mirrors the camera->host format: the short at
        // offset 6 is the payload length and payload begins at offset 12.
        writeHeader(packet, 20, length, socketId);
        System.arraycopy(data, 0, packet, 12, length);
        sendUsb(packet, packet.length);
    }

    private void sendConnect(int socketId, int remotePort) throws IOException {
        byte[] packet = new byte[16];
        writeHeader(packet, 10, 4, socketId);
        littleInt(packet, 12, remotePort);
        sendUsb(packet, packet.length);
    }

    private void sendClose(int socketId) {
        try {
            byte[] packet = new byte[12];
            writeHeader(packet, 30, 0, socketId);
            sendUsb(packet, packet.length);
        } catch (IOException ignored) {
        }
    }

    private void sendOverflow(int socketId, boolean pause) {
        try {
            byte[] packet = new byte[16];
            writeHeader(packet, 21, 4, socketId);
            littleInt(packet, 12, pause ? 1 : 0);
            sendUsb(packet, packet.length);
        } catch (IOException ignored) {
        }
    }

    private void sendUsb(byte[] data, int length) throws IOException {
        synchronized (usbWriteLock) {
            UsbDeviceConnection current = connection;
            if (!running || current == null || bulkOut == null) {
                throw new IOException("TCP2USB transport is closed");
            }
            int written = current.bulkTransfer(bulkOut, data, length,
                    USB_WRITE_TIMEOUT_MS);
            if (written != length) {
                throw new IOException("USB bulk OUT wrote " + written + " of " + length);
            }
        }
    }

    private static void writeHeader(byte[] packet, int type, int headerExtra, int socketId) {
        System.arraycopy(MAGIC, 0, packet, 0, MAGIC.length);
        packet[5] = (byte) type;
        packet[6] = (byte) (headerExtra & 0xFF);
        packet[7] = (byte) ((headerExtra >> 8) & 0xFF);
        littleInt(packet, 8, socketId);
    }

    private static int littleInt(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    private static void littleInt(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >> 8) & 0xFF);
        data[offset + 2] = (byte) ((value >> 16) & 0xFF);
        data[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }

    @Override
    public void close() {
        UsbDeviceConnection toClose;
        UsbInterface iface;
        synchronized (stateLock) {
            if (!running && connection == null) {
                return;
            }
            running = false;
            for (ServerSocket server : portServers.values()) {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
            }
            portServers.clear();
            for (LocalConnection local : connections.values()) {
                local.close(false);
            }
            connections.clear();
            for (IntReply reply : connectReplies.values()) {
                reply.complete(-1);
            }
            connectReplies.clear();
            toClose = connection;
            iface = usbInterface;
            connection = null;
            usbInterface = null;
            bulkIn = null;
            bulkOut = null;
            device = null;
        }
        if (toClose != null) {
            try {
                if (iface != null) {
                    toClose.releaseInterface(iface);
                }
            } catch (RuntimeException ignored) {
            }
            try {
                toClose.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final class LocalConnection {
        final Socket socket;
        final int id;
        final int cameraPort;
        final Object flowLock = new Object();
        final byte[] readBuffer = new byte[LOCAL_DATA_CHUNK];
        volatile boolean closed;
        volatile boolean paused;
        Thread localReader;

        LocalConnection(Socket socket, int id, int cameraPort) {
            this.socket = socket;
            this.id = id;
            this.cameraPort = cameraPort;
        }

        void start() {
            CountDownLatch latch = new CountDownLatch(1);
            IntReply reply = new IntReply(latch);
            connectReplies.put(id, reply);
            try {
                sendConnect(id, cameraPort);
            } catch (IOException e) {
                connectReplies.remove(id);
                Log.w(TAG, "connect request failed id=" + id + ": " + e.getMessage());
                close(true);
                return;
            }
            try {
                if (!latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    connectReplies.remove(id);
                    Log.w(TAG, "connect timeout id=" + id + " cameraPort=" + cameraPort);
                    close(true);
                    return;
                }
                if (reply.value != 0) {
                    Log.w(TAG, "camera rejected connect id=" + id
                            + " cameraPort=" + cameraPort + " ret=" + reply.value);
                    close(true);
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                connectReplies.remove(id);
                close(true);
                return;
            }
            localReader = new Thread(this::readLocal, "vpai-local-read-" + id);
            localReader.setDaemon(true);
            localReader.start();
        }

        private void readLocal() {
            try {
                while (!closed) {
                    synchronized (flowLock) {
                        while (paused && !closed) {
                            flowLock.wait();
                        }
                    }
                    int read = socket.getInputStream().read(readBuffer);
                    if (read < 0) {
                        break;
                    }
                    if (read > 0) {
                        sendData(id, readBuffer, read);
                    }
                }
            } catch (Exception e) {
                if (!closed) {
                    Log.d(TAG, "local read id=" + id + " ended: " + e.getMessage());
                }
            } finally {
                close(true);
            }
        }

        void writeFromCamera(byte[] data) {
            if (closed) {
                return;
            }
            try {
                socket.getOutputStream().write(data);
                socket.getOutputStream().flush();
            } catch (IOException e) {
                close(true);
            }
        }

        void setPaused(boolean pause) {
            paused = pause;
            if (!pause) {
                synchronized (flowLock) {
                    flowLock.notifyAll();
                }
            }
        }

        void close(boolean notifyCamera) {
            if (closed) {
                return;
            }
            closed = true;
            connections.remove(id, this);
            if (notifyCamera) {
                sendClose(id);
            }
            synchronized (flowLock) {
                flowLock.notifyAll();
            }
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class IntReply {
        final CountDownLatch latch;
        volatile int value;

        IntReply(CountDownLatch latch) {
            this.latch = latch;
        }

        void complete(int value) {
            if (latch.getCount() > 0) {
                this.value = value;
                latch.countDown();
            }
        }
    }

    private static final class PacketBuffer {
        private byte[] data = new byte[65536];
        private int length;

        void append(byte[] source, int offset, int count) {
            if (length + count > data.length) {
                int newSize = Math.max(data.length * 2, length + count + 1024);
                byte[] bigger = new byte[newSize];
                System.arraycopy(data, 0, bigger, 0, length);
                data = bigger;
            }
            System.arraycopy(source, offset, data, length, count);
            length += count;
        }

        void append(byte[] source, int count) {
            append(source, 0, count);
        }

        int size() {
            return length;
        }

        int u8(int offset) {
            return data[offset] & 0xFF;
        }

        int u16(int offset) {
            return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
        }

        int i32(int offset) {
            return littleInt(data, offset);
        }

        int findMagic() {
            for (int i = 0; i + MAGIC.length <= length; i++) {
                boolean match = true;
                for (int m = 0; m < MAGIC.length; m++) {
                    if (data[i + m] != MAGIC[m]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return i;
                }
            }
            return -1;
        }

        byte[] slice(int offset, int count) {
            byte[] result = new byte[count];
            System.arraycopy(data, offset, result, 0, count);
            return result;
        }

        void consume(int count) {
            if (count <= 0) {
                return;
            }
            if (count >= length) {
                length = 0;
                return;
            }
            System.arraycopy(data, count, data, 0, length - count);
            length -= count;
        }

        void dropToEnd() {
            if (length > MAGIC.length - 1) {
                int keep = MAGIC.length - 1;
                System.arraycopy(data, length - keep, data, 0, keep);
                length = keep;
            }
        }
    }
}
