package ru.miacomsoft.cv60.camera.vpai;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ru.miacomsoft.cv60.camera.CameraDevice;
import ru.miacomsoft.cv60.camera.CameraException;
import ru.miacomsoft.cv60.camera.CameraResolution;
import ru.miacomsoft.cv60.camera.LiveFrame;

/**
 * VIA VPai camera over the USB TCP2USB bridge (0525:a4a0).
 *
 * <p>The decompiled VPai application talks to this camera with two WebSockets
 * carried inside the USB bulk transport: a control socket on camera port 8721
 * ({@code /req}, JSON field {@code action}) and a media socket on port 8720
 * ({@code /Vpaimedia}, JSON field {@code cmd}).  The media socket delivers
 * H.264 frames as binary WebSocket messages whose payload is a small JSON
 * header followed by an Annex-B H.264 access unit.</p>
 *
 * <p>This class has the same public shape as the HUAWEI CV60 implementation so
 * {@code CameraSession} can use either camera without changing its own logic.</p>
 */
public final class VpaiCamera implements CameraDevice {
    private static final String TAG = "CV60-Vpai";

    private static final int[][] LIVE_MODES = {
            {1920, 960},
            {2048, 1024}
    };

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int CONTROL_TIMEOUT_MS = 5000;
    private static final int PREVIEW_TIMEOUT_MS = 12000;
    private static final int PHOTO_TIMEOUT_MS = 30000;
    private static final int FRAME_QUEUE_SIZE = 128;

    private final Context context;
    private final LinkedBlockingQueue<LiveFrame> frames =
            new LinkedBlockingQueue<>(FRAME_QUEUE_SIZE);
    private final Map<Integer, Reply> controlReplies = new ConcurrentHashMap<>();
    private final Map<String, Reply> mediaReplies = new ConcurrentHashMap<>();
    private final AtomicInteger nextCookie = new AtomicInteger(1);
    private final Object controlRequestLock = new Object();
    private final Object mediaRequestLock = new Object();
    private final Object openLock = new Object();
    private final Object assemblerLock = new Object();

    private VpaiUsbBridge bridge;
    private volatile VpaiWebSocket controlSocket;
    private volatile VpaiWebSocket mediaSocket;
    private volatile boolean opened;
    private volatile boolean live;
    private volatile boolean mediaClosed;
    private volatile String mediaError;
    private volatile String controlError;
    private volatile int controlLocalPort = -1;
    private volatile int mediaLocalPort = -1;
    private volatile int liveWidth = 1920;
    private volatile int liveHeight = 960;
    private volatile int liveResolutionSetting = CameraResolution.LIVE_1920x960;
    private volatile VpaiDeviceInfo deviceInfo;
    private volatile String pid;
    private volatile int frameCount;
    private byte[] annexBuffer = new byte[0];
    private final List<byte[]> accessUnitNals = new ArrayList<>();
    private boolean accessUnitHasVcl;
    private volatile boolean keepAliveRunning;
    private Thread keepAliveThread;

    public VpaiCamera(Context context) {
        this.context = context.getApplicationContext();
    }

    public VpaiDeviceInfo getDeviceInfo() {
        return deviceInfo;
    }

    public String getPid() {
        return pid;
    }

    @Override
    public void open(UsbDevice device) throws CameraException {
        synchronized (openLock) {
            if (opened) {
                return;
            }
            UsbManager usbManager = (UsbManager) context.getSystemService(
                    Context.USB_SERVICE);
            long deadline = System.currentTimeMillis() + 30000L;
            Exception lastFailure = null;
            int attempt = 0;
            while (true) {
                attempt++;
                try {
                    openOnce(device);
                    if (attempt > 1) {
                        Log.i(TAG, "VPai connected after " + attempt + " attempts");
                    }
                    return;
                } catch (Exception e) {
                    lastFailure = e;
                    close();
                    if (device == null || usbManager == null
                            || !usbManager.getDeviceList().containsKey(
                                    device.getDeviceName())
                            || System.currentTimeMillis() >= deadline) {
                        throw new CameraException("Не удалось открыть камеру VPai: "
                                + e.getMessage(), e);
                    }
                    Log.w(TAG, "VPai open attempt " + attempt + " failed ("
                            + e.getMessage() + "), retrying...");
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CameraException("Открытие камеры VPai прервано",
                                lastFailure);
                    }
                }
            }
        }
    }

    private void openOnce(UsbDevice device) throws Exception {
        bridge = new VpaiUsbBridge(context);
        bridge.open(device);
        pid = bridge.getPid();
        controlLocalPort = bridge.mapPort(VpaiCommands.CONTROL_PORT);
        mediaLocalPort = bridge.mapPort(VpaiCommands.MEDIA_PORT);
        opened = true;
        mediaClosed = false;
        mediaError = null;
        controlError = null;
        deviceInfo = null;
        connectControl();
        connectMedia();
        requestSyncTime();
        try {
            JSONObject request = new JSONObject();
            request.put(VpaiCommands.FIELD_RANDOM, randomToken());
            JSONObject info = controlRequest(VpaiCommands.CTRL_GET_DEVICE_INFO,
                    request, CONTROL_TIMEOUT_MS);
            deviceInfo = VpaiDeviceInfo.parse(info.toString());
            if (deviceInfo != null) {
                Log.i(TAG, "VPai device info: " + deviceInfo.describe());
            }
        } catch (CameraException e) {
            Log.w(TAG, "getdeviceinfo failed (continuing): " + e.getMessage());
        }
        startKeepAlive();
    }

    private void connectControl() throws CameraException {
        try {
            controlSocket = VpaiWebSocket.connect("127.0.0.1", controlLocalPort,
                    VpaiCommands.CONTROL_PATH, "ctrl", new VpaiWebSocket.Listener() {
                        @Override
                        public void onOpen(VpaiWebSocket socket) {
                        }

                        @Override
                        public void onText(String text) {
                            handleControlText(text);
                        }

                        @Override
                        public void onBinary(byte[] data) {
                        }

                        @Override
                        public void onClosed(String reason) {
                            controlError = "control connection closed: " + reason;
                            failAll(controlReplies, controlError);
                        }
                    }, CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            throw new CameraException("Не удалось подключиться к управляющему WebSocket VPai: "
                    + e.getMessage(), e);
        }
    }

    private void connectMedia() throws CameraException {
        try {
            mediaSocket = VpaiWebSocket.connect("127.0.0.1", mediaLocalPort,
                    VpaiCommands.MEDIA_PATH, "media", new VpaiWebSocket.Listener() {
                        @Override
                        public void onOpen(VpaiWebSocket socket) {
                        }

                        @Override
                        public void onText(String text) {
                            handleMediaText(text);
                        }

                        @Override
                        public void onBinary(byte[] data) {
                            handleMediaBinary(data);
                        }

                        @Override
                        public void onClosed(String reason) {
                            mediaClosed = true;
                            mediaError = "media connection closed: " + reason;
                            failAll(mediaReplies, mediaError);
                        }
                    }, CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            throw new CameraException("Не удалось подключиться к медиа WebSocket VPai: "
                    + e.getMessage(), e);
        }
    }

    private void handleControlText(String text) {
        try {
            JSONObject object = new JSONObject(text);
            int cookie = object.optInt(VpaiCommands.FIELD_COOKIE, -1);
            Reply reply = controlReplies.remove(cookie);
            if (reply != null) {
                reply.complete(object);
            }
        } catch (Exception e) {
            Log.w(TAG, "control message parse failed: " + e.getMessage());
        }
    }

    private void handleMediaText(String text) {
        try {
            JSONObject object = new JSONObject(text);
            String cmd = object.optString(VpaiCommands.FIELD_CMD, "");
            if (cmd.isEmpty()) {
                return;
            }
            Reply reply = mediaReplies.remove(cmd);
            if (reply != null) {
                reply.complete(object);
            }
            if (VpaiCommands.MEDIA_TAKING_PICTURE.equals(cmd)) {
                Log.d(TAG, "takingPic: " + text);
            }
        } catch (Exception e) {
            Log.w(TAG, "media message parse failed: " + e.getMessage());
        }
    }

    /**
     * Binary media message layout: JSON header, one delimiter byte, then an
     * Annex-B H.264 access unit.  The exact delimiter is not relied on: the
     * parser locates the first H.264 start code after the JSON object.
     */
    private void handleMediaBinary(byte[] message) {
        if (message == null || message.length == 0) {
            return;
        }
        int jsonEnd = -1;
        JSONObject header = null;
        if (message[0] == '{') {
            jsonEnd = findJsonEnd(message);
            if (jsonEnd > 0) {
                try {
                    header = new JSONObject(new String(message, 0, jsonEnd + 1,
                            StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                }
            }
        }
        int audio = header == null ? 0 : header.optInt(VpaiCommands.FIELD_AUDIO, 0);
        if (audio == 1) {
            return;
        }
        int rawStart;
        if (jsonEnd > 0) {
            rawStart = Math.min(jsonEnd + 3, message.length);
            int limit = Math.min(jsonEnd + 8, message.length);
            for (int i = jsonEnd + 1; i + 2 < limit; i++) {
                if (message[i] == 0 && message[i + 1] == 0 && message[i + 2] == 1) {
                    rawStart = i;
                    break;
                }
            }
        } else {
            int start = findAnnexBStart(message, 0);
            rawStart = start >= 0 ? start : 0;
        }
        if (rawStart >= message.length) {
            return;
        }
        appendAnnexB(Arrays.copyOfRange(message, rawStart, message.length));
    }

    /**
     * The camera can split a NAL or an access unit across several binary
     * WebSocket messages.  This is the same stream reassembly algorithm used
     * by the working WebUSB implementation: keep an Annex-B byte buffer, wait
     * for the next start code before emitting a NAL, and use first_mb_in_slice
     * to detect the boundary between pictures.
     */
    private void appendAnnexB(byte[] data) {
        synchronized (assemblerLock) {
            byte[] combined = new byte[annexBuffer.length + data.length];
            System.arraycopy(annexBuffer, 0, combined, 0, annexBuffer.length);
            System.arraycopy(data, 0, combined, annexBuffer.length, data.length);
            annexBuffer = combined;
            int firstStart = findStartCode3(annexBuffer, 0);
            if (firstStart < 0) {
                if (annexBuffer.length > 3) {
                    annexBuffer = Arrays.copyOfRange(annexBuffer,
                            annexBuffer.length - 3, annexBuffer.length);
                }
                return;
            }
            if (firstStart > 0) {
                annexBuffer = Arrays.copyOfRange(annexBuffer, firstStart,
                        annexBuffer.length);
            }
            int searchFrom = 3;
            int nalStart = 3;
            while (true) {
                int next = findStartCode3(annexBuffer, searchFrom);
                if (next < 0) {
                    break;
                }
                int end = next;
                while (end > nalStart && annexBuffer[end - 1] == 0) {
                    end--;
                }
                if (end > nalStart) {
                    onNal(Arrays.copyOfRange(annexBuffer, nalStart, end));
                }
                searchFrom = next + 3;
                nalStart = next + 3;
            }
            annexBuffer = Arrays.copyOfRange(annexBuffer, nalStart - 3,
                    annexBuffer.length);
        }
    }

    private void onNal(byte[] nal) {
        if (nal == null || nal.length == 0) {
            return;
        }
        int type = nal[0] & 0x1F;
        if (type == 9) {
            if (!accessUnitNals.isEmpty()) {
                flushAccessUnit();
            }
            accessUnitNals.add(nal);
            return;
        }
        if (type >= 1 && type <= 5) {
            if (accessUnitHasVcl && nal.length >= 2 && (nal[1] & 0x80) != 0) {
                flushAccessUnit();
            }
            accessUnitNals.add(nal);
            accessUnitHasVcl = true;
            return;
        }
        accessUnitNals.add(nal);
    }

    private void flushAccessUnit() {
        if (accessUnitNals.isEmpty()) {
            return;
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] nal : accessUnitNals) {
            output.write(0);
            output.write(0);
            output.write(0);
            output.write(1);
            output.write(nal, 0, nal.length);
        }
        accessUnitNals.clear();
        accessUnitHasVcl = false;
        enqueueFrame(output.toByteArray());
    }

    private void enqueueFrame(byte[] data) {
        LiveFrame frame = new LiveFrame(data, liveWidth, liveHeight,
                liveResolutionSetting, System.currentTimeMillis());
        if (!frames.offer(frame)) {
            frames.poll();
            frames.offer(frame);
        }
        frameCount++;
    }

    private void resetAssembler() {
        synchronized (assemblerLock) {
            annexBuffer = new byte[0];
            accessUnitNals.clear();
            accessUnitHasVcl = false;
        }
    }

    private static int findStartCode3(byte[] data, int from) {
        for (int i = Math.max(0, from); i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private static int findJsonEnd(byte[] data) {
        int opens = 0;
        int closes = 0;
        boolean started = false;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '{') {
                opens++;
                started = true;
            } else if (data[i] == '}') {
                closes++;
            }
            if (started && opens > 0 && opens == closes) {
                return i;
            }
        }
        return -1;
    }

    private static int findAnnexBStart(byte[] data, int from) {
        for (int i = Math.max(0, from); i + 2 < data.length; i++) {
            if (i + 3 < data.length
                    && data[i] == 0 && data[i + 1] == 0
                    && data[i + 2] == 0 && data[i + 3] == 1) {
                return i;
            }
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private static String randomToken() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    private void requestSyncTime() {
        try {
            Calendar calendar = Calendar.getInstance();
            JSONObject fields = new JSONObject();
            fields.put(VpaiCommands.FIELD_DATE, String.format(Locale.US, "%d/%d/%d",
                    calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1,
                    calendar.get(Calendar.DAY_OF_MONTH)));
            fields.put(VpaiCommands.FIELD_TIME, String.format(Locale.US, "%d:%d:%d",
                    calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE),
                    calendar.get(Calendar.SECOND)));
            fields.put(VpaiCommands.FIELD_TIMEZONE,
                    TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT));
            controlNoWait(VpaiCommands.CTRL_SYNC_TIME, fields);
        } catch (Exception e) {
            Log.w(TAG, "sync time failed: " + e.getMessage());
        }
    }

    private void startKeepAlive() {
        if (keepAliveRunning) {
            return;
        }
        keepAliveRunning = true;
        keepAliveThread = new Thread(() -> {
            while (keepAliveRunning && opened) {
                try {
                    Thread.sleep(5000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!keepAliveRunning || !opened) {
                    break;
                }
                try {
                    JSONObject fields = new JSONObject();
                    fields.put(VpaiCommands.FIELD_RANDOM, randomToken());
                    controlNoWait(VpaiCommands.CTRL_GET_DEVICE_INFO, fields);
                } catch (Exception ignored) {
                }
            }
        }, "vpai-keepalive");
        keepAliveThread.setDaemon(true);
        keepAliveThread.start();
    }

    private void stopKeepAlive() {
        keepAliveRunning = false;
        Thread thread = keepAliveThread;
        keepAliveThread = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void controlNoWait(String action, JSONObject fields) {
        VpaiWebSocket socket = controlSocket;
        if (socket == null || !socket.isOpen()) {
            return;
        }
        try {
            JSONObject request = fields == null ? new JSONObject() : fields;
            request.put(VpaiCommands.FIELD_ACTION, action);
            request.put(VpaiCommands.FIELD_COOKIE, nextCookie.incrementAndGet());
            socket.sendText(request.toString());
        } catch (Exception e) {
            Log.w(TAG, "control send failed: " + e.getMessage());
        }
    }

    private void mediaNoWait(String cmd, JSONObject fields) {
        VpaiWebSocket socket = mediaSocket;
        if (socket == null || !socket.isOpen()) {
            return;
        }
        try {
            JSONObject request = fields == null ? new JSONObject() : fields;
            request.put(VpaiCommands.FIELD_CMD, cmd);
            request.put(VpaiCommands.FIELD_COOKIE, nextCookie.incrementAndGet());
            socket.sendText(request.toString());
        } catch (Exception e) {
            Log.w(TAG, "media send failed: " + e.getMessage());
        }
    }

    private JSONObject controlRequest(String action, JSONObject fields, long timeoutMs)
            throws CameraException {
        synchronized (controlRequestLock) {
            VpaiWebSocket socket = controlSocket;
            if (socket == null || !socket.isOpen()) {
                throw new CameraException("Управляющий WebSocket VPai не подключён");
            }
            int cookie = nextCookie.incrementAndGet();
            JSONObject request = fields == null ? new JSONObject() : fields;
            try {
                request.put(VpaiCommands.FIELD_ACTION, action);
                request.put(VpaiCommands.FIELD_COOKIE, cookie);
            } catch (Exception e) {
                throw new CameraException("Ошибка сборки команды " + action, e);
            }
            Reply reply = new Reply();
            controlReplies.put(cookie, reply);
            try {
                socket.sendText(request.toString());
                JSONObject result = reply.await(timeoutMs);
                if (result == null) {
                    throw new CameraException("Таймаут команды VPai " + action);
                }
                return result;
            } catch (IOException e) {
                throw new CameraException("Ошибка отправки команды VPai " + action, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CameraException("Команда VPai прервана: " + action, e);
            } finally {
                controlReplies.remove(cookie);
            }
        }
    }

    private JSONObject mediaRequest(String cmd, JSONObject fields, long timeoutMs)
            throws CameraException {
        synchronized (mediaRequestLock) {
            VpaiWebSocket socket = mediaSocket;
            if (socket == null || !socket.isOpen()) {
                throw new CameraException("Медиа WebSocket VPai не подключён");
            }
            int cookie = nextCookie.incrementAndGet();
            JSONObject request = fields == null ? new JSONObject() : fields;
            try {
                request.put(VpaiCommands.FIELD_CMD, cmd);
                request.put(VpaiCommands.FIELD_COOKIE, cookie);
            } catch (Exception e) {
                throw new CameraException("Ошибка сборки медиа-команды " + cmd, e);
            }
            Reply reply = new Reply();
            mediaReplies.put(cmd, reply);
            try {
                socket.sendText(request.toString());
                JSONObject result = reply.await(timeoutMs);
                if (result == null) {
                    throw new CameraException("Таймаут медиа-команды VPai " + cmd);
                }
                return result;
            } catch (IOException e) {
                throw new CameraException("Ошибка отправки медиа-команды VPai " + cmd, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CameraException("Медиа-команда VPai прервана: " + cmd, e);
            } finally {
                mediaReplies.remove(cmd);
            }
        }
    }

    /**
     * Generic access to the complete control command set of the decompiled
     * VPai application.  See {@link VpaiCommands} for action names and fields.
     */
    public JSONObject requestControl(String action, JSONObject fields, long timeoutMs)
            throws CameraException {
        return controlRequest(action, fields, timeoutMs);
    }

    /**
     * Generic access to the complete media command set of the decompiled VPai
     * application.
     */
    public JSONObject requestMedia(String cmd, JSONObject fields, long timeoutMs)
            throws CameraException {
        return mediaRequest(cmd, fields, timeoutMs);
    }

    // ------------------------------------------------------------------
    // Convenience wrappers for the complete decompiled command set.
    // They are available to future UI/automation code; CameraSession uses
    // the live/photo methods above.
    // ------------------------------------------------------------------

    public JSONArray getRemoteFileList() throws CameraException {
        return requestControl(VpaiCommands.CTRL_GET_FILE_LIST, null,
                CONTROL_TIMEOUT_MS).optJSONArray("list");
    }

    public JSONObject deleteRemoteFiles(JSONArray filenames) throws CameraException {
        JSONObject fields = new JSONObject();
        JSONArray list = new JSONArray();
        try {
            if (filenames != null) {
                for (int i = 0; i < filenames.length(); i++) {
                    JSONObject item = new JSONObject();
                    item.put(VpaiCommands.FIELD_FILENAME, filenames.optString(i, ""));
                    list.put(item);
                }
            }
            fields.put(VpaiCommands.FIELD_LIST, list);
        } catch (Exception e) {
            throw new CameraException("Не удалось собрать список удаления", e);
        }
        return requestControl(VpaiCommands.CTRL_DELETE_FILES, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setLanguage(String language) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_LANGUAGE, language);
        } catch (Exception e) {
            throw new CameraException("setLanguage", e);
        }
        return requestControl(VpaiCommands.CTRL_SET_LANGUAGE, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setWifiApPassword(String password) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_PASSWORD, password);
        } catch (Exception e) {
            throw new CameraException("setWifiApPassword", e);
        }
        return requestControl(VpaiCommands.CTRL_SET_WIFI_AP_INFO, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setWifiStation(String ssid, String password, String security)
            throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_SSID, ssid);
            fields.put(VpaiCommands.FIELD_PASSWORD, password);
            fields.put(VpaiCommands.FIELD_SECURITY, security);
        } catch (Exception e) {
            throw new CameraException("setWifiStation", e);
        }
        return requestControl(VpaiCommands.CTRL_SET_WIFI_STATION_INFO, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject forgetWifiNetwork(String ssid) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_SSID, ssid);
        } catch (Exception e) {
            throw new CameraException("forgetWifiNetwork", e);
        }
        return requestControl(VpaiCommands.CTRL_FORGET_NETWORK, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject getWifiList() throws CameraException {
        return requestControl(VpaiCommands.CTRL_GET_WIFI_LIST, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject enableInternet(boolean enabled) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_NETWORK_STATUS, enabled ? 1 : 0);
        } catch (Exception e) {
            throw new CameraException("enableInternet", e);
        }
        return requestControl(VpaiCommands.CTRL_ENABLE_INTERNET, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setWifiScanInterval(int seconds) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_INTERVAL, seconds);
        } catch (Exception e) {
            throw new CameraException("setWifiScanInterval", e);
        }
        return requestControl(VpaiCommands.CTRL_SET_WIFI_SCAN_INTERVAL, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject restartCamera() throws CameraException {
        return requestControl(VpaiCommands.CTRL_RESTART_DEVICE, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setDeviceShutdownTime(String value) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_IDLE_TIME, value);
        } catch (Exception e) {
            throw new CameraException("setDeviceShutdownTime", e);
        }
        return requestControl(VpaiCommands.CTRL_SET_CONFIG, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject startCameraRecording() throws CameraException {
        return requestControl(VpaiCommands.CTRL_START_RECORD, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject stopCameraRecording() throws CameraException {
        return requestControl(VpaiCommands.CTRL_STOP_RECORD, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setAudioOn(boolean enabled) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_AUDIO, enabled ? 1 : 0);
        } catch (Exception e) {
            throw new CameraException("setAudioOn", e);
        }
        return requestMedia(VpaiCommands.MEDIA_AUDIO_ON, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject setVideoBitrate(int bitsPerSecond) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_VIDEO_BPS, bitsPerSecond);
        } catch (Exception e) {
            throw new CameraException("setVideoBitrate", e);
        }
        return requestMedia(VpaiCommands.MEDIA_SET_VIDEO_CONFIG, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject getVideoInfo() throws CameraException {
        return requestMedia(VpaiCommands.MEDIA_VIDEO_INFO, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject toggleRecording(int timeLimit, int timeLapse)
            throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put("timelimit", timeLimit);
            fields.put("timelapse", timeLapse);
        } catch (Exception e) {
            throw new CameraException("toggleRecording", e);
        }
        return requestMedia(VpaiCommands.MEDIA_TOGGLE_RECORD, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject startMediaRecording() throws CameraException {
        return requestMedia(VpaiCommands.MEDIA_START_RECORD, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject stopMediaRecording() throws CameraException {
        return requestMedia(VpaiCommands.MEDIA_STOP_RECORD, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject seekRecording(int value) throws CameraException {
        return requestMedia(VpaiCommands.MEDIA_SEEK, null, CONTROL_TIMEOUT_MS);
    }

    public JSONObject startLiveStream(String url, String streamId, int width,
                                      int height, String title, long time)
            throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_STREAM_URL, url);
            fields.put(VpaiCommands.FIELD_STREAM_ID, streamId);
            fields.put(VpaiCommands.FIELD_WIDTH, width);
            fields.put(VpaiCommands.FIELD_HEIGHT, height);
            fields.put(VpaiCommands.FIELD_TITLE, title);
            fields.put(VpaiCommands.FIELD_TIME, time);
        } catch (Exception e) {
            throw new CameraException("startLiveStream", e);
        }
        return requestMedia(VpaiCommands.MEDIA_START_LIVESTREAM, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject stopLiveStream(String streamId) throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_STREAM_ID, streamId);
        } catch (Exception e) {
            throw new CameraException("stopLiveStream", e);
        }
        return requestMedia(VpaiCommands.MEDIA_STOP_LIVESTREAM, fields,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject getLiveStreamStatus() throws CameraException {
        return requestMedia(VpaiCommands.MEDIA_GET_LIVESTREAM_STATUS, null,
                CONTROL_TIMEOUT_MS);
    }

    public JSONObject updateLocation(double latitude, double longitude)
            throws CameraException {
        JSONObject fields = new JSONObject();
        try {
            fields.put(VpaiCommands.FIELD_LOCATION_LATITUDE, latitude);
            fields.put(VpaiCommands.FIELD_LOCATION_LONGITUDE, longitude);
        } catch (Exception e) {
            throw new CameraException("updateLocation", e);
        }
        return requestMedia(VpaiCommands.MEDIA_SET_LOCATION, fields,
                CONTROL_TIMEOUT_MS);
    }

    @Override
    public void setLogoType(int logoType) throws CameraException {
        // The VIA VPai WebSocket API has no watermark command.  The command is
        // intentionally a no-op so the generic camera workflow stays intact.
    }

    @Override
    public void setPhotoResolution(int setting) throws CameraException {
        // WS-mode VPai chooses its own still resolution; the command exists for
        // VTP-phase cameras only and is not part of the WS protocol.
    }

    @Override
    public void setVideoResolution(int setting) throws CameraException {
        int[] mode = chooseLiveMode(setting);
        liveWidth = mode[0];
        liveHeight = mode[1];
        liveResolutionSetting = setting;
        if (mediaSocket != null && mediaSocket.isOpen()) {
            try {
                JSONObject fields = new JSONObject();
                fields.put(VpaiCommands.FIELD_WIDTH, mode[0]);
                fields.put(VpaiCommands.FIELD_HEIGHT, mode[1]);
                mediaNoWait(VpaiCommands.MEDIA_SET_RESOLUTION, fields);
            } catch (Exception e) {
                throw new CameraException("Не удалось задать разрешение VPai", e);
            }
        }
    }

    private int[] chooseLiveMode(int setting) {
        int targetWidth = CameraResolution.liveWidth(setting);
        int targetHeight = CameraResolution.liveHeight(setting);
        int[] best = LIVE_MODES[0];
        int bestScore = Integer.MAX_VALUE;
        for (int[] mode : LIVE_MODES) {
            int score = Math.abs(mode[0] - targetWidth) + Math.abs(mode[1] - targetHeight);
            if (score < bestScore) {
                bestScore = score;
                best = mode;
            }
        }
        return best;
    }

    @Override
    public void startLiveView(int resolutionSetting) throws CameraException {
        if (!opened) {
            throw new CameraException("Камера VPai не открыта");
        }
        if (mediaClosed || mediaSocket == null || !mediaSocket.isOpen()) {
            throw new CameraException("Медиа-канал VPai закрыт: "
                    + (mediaError == null ? "нет соединения" : mediaError));
        }
        int[] mode = chooseLiveMode(resolutionSetting);
        liveWidth = mode[0];
        liveHeight = mode[1];
        liveResolutionSetting = resolutionSetting;
        frames.clear();
        frameCount = 0;
        resetAssembler();
        try {
            JSONObject resolution = new JSONObject();
            resolution.put(VpaiCommands.FIELD_WIDTH, mode[0]);
            resolution.put(VpaiCommands.FIELD_HEIGHT, mode[1]);
            mediaNoWait(VpaiCommands.MEDIA_SET_RESOLUTION, resolution);

            JSONObject audio = new JSONObject();
            audio.put(VpaiCommands.FIELD_AUDIO, 0);
            mediaNoWait(VpaiCommands.MEDIA_AUDIO_ON, audio);

            JSONObject response = mediaRequest(VpaiCommands.MEDIA_START_PREVIEW,
                    null, PREVIEW_TIMEOUT_MS);
            int ret = response.optInt(VpaiCommands.FIELD_RET, 0);
            if (ret == -2) {
                // Preview was already left active (for example by a previous
                // app run).  Stop it and start again so this camera owns the
                // stream.
                Log.w(TAG, "startPrv returned -2 (already started); restarting preview");
                try {
                    mediaRequest(VpaiCommands.MEDIA_STOP_PREVIEW, null, 3000);
                } catch (CameraException ignored) {
                }
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                response = mediaRequest(VpaiCommands.MEDIA_START_PREVIEW, null,
                        PREVIEW_TIMEOUT_MS);
                ret = response.optInt(VpaiCommands.FIELD_RET, 0);
            }
            if (ret != 0 && ret != -2) {
                throw new CameraException("VPai не запустил preview: ret=" + ret
                        + " " + response);
            }
        } catch (CameraException e) {
            // Some firmware revisions stream video without sending a startPrv
            // text ACK.  The WebUSB implementation treats that timeout as
            // success; the frame reader will report a real failure if no
            // frames arrive.
            if (mediaClosed) {
                throw e;
            }
            String message = e.getMessage();
            if (message != null && message.contains("Таймаут")) {
                Log.w(TAG, "startPrv ACK timeout; assuming preview started: "
                        + message);
            } else {
                throw e;
            }
        } catch (Exception e) {
            throw new CameraException("Ошибка запуска preview VPai", e);
        }
        live = true;
        Log.i(TAG, "VPai preview started: " + liveWidth + "x" + liveHeight
                + " setting=" + resolutionSetting);
    }

    @Override
    public void stopLiveView() throws CameraException {
        if (!opened) {
            return;
        }
        if (mediaSocket != null && mediaSocket.isOpen()) {
            mediaNoWait(VpaiCommands.MEDIA_STOP_PREVIEW, null);
        }
        live = false;
    }

    @Override
    public LiveFrame readLiveViewFrame() throws CameraException {
        if (!live) {
            throw new CameraException("Live-view VPai не запущен");
        }
        long deadline = System.currentTimeMillis() + 15000L;
        while (true) {
            try {
                LiveFrame frame = frames.poll(1, TimeUnit.SECONDS);
                if (frame != null) {
                    return frame;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CameraException("Ожидание кадра VPai прервано", e);
            }
            if (mediaClosed) {
                throw new CameraException("Медиа-канал VPai закрыт: "
                        + (mediaError == null ? "нет данных" : mediaError));
            }
            if (!live) {
                throw new CameraException("Live-view VPai остановлен");
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new CameraException("Таймаут ожидания кадра VPai");
            }
        }
    }

    @Override
    public boolean isLiveViewRunning() {
        return live;
    }

    @Override
    public void capturePhoto(OutputStream out, int orientation, int photoResolution)
            throws CameraException, IOException {
        if (!opened || !live) {
            throw new CameraException("Live-view VPai не запущен");
        }
        JSONObject take = mediaRequest(VpaiCommands.MEDIA_TAKE_PICTURE, null,
                PHOTO_TIMEOUT_MS);
        int ret = take.optInt(VpaiCommands.FIELD_RET, 0);
        String filename = take.optString(VpaiCommands.FIELD_FILENAME, "");
        int flag = take.optInt(VpaiCommands.FIELD_FLAG, -1);
        Log.i(TAG, "takePic result: " + take);
        if (ret != 0) {
            throw new CameraException("VPai не выполнил съёмку: ret=" + ret);
        }
        if (filename == null || filename.isEmpty()) {
            throw new CameraException("VPai не вернул имя файла снимка");
        }
        downloadPhoto(filename, out);
        if (flag == 1) {
            // flag=1 means the photo was written to the small /tmp tmpfs
            // (no SD card).  The decompiled app downloads then removes it so
            // the 16 MB temporary filesystem does not fill up.
            deleteRemoteFileQuietly(filename);
        }
    }

    private void downloadPhoto(String filename, OutputStream out)
            throws CameraException, IOException {
        Set<Integer> ports = new LinkedHashSet<>();
        String path = filename;
        if (filename.startsWith("http://") || filename.startsWith("https://")) {
            try {
                URI uri = URI.create(filename);
                String rawPath = uri.getRawPath();
                if (rawPath == null || rawPath.isEmpty()) {
                    rawPath = "/";
                }
                path = rawPath;
                if (uri.getRawQuery() != null) {
                    path += "?" + uri.getRawQuery();
                }
                if (uri.getPort() > 0) {
                    ports.add(uri.getPort());
                }
            } catch (Exception e) {
                Log.w(TAG, "bad photo URL: " + filename);
            }
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        ports.add(VpaiCommands.CONTROL_PORT);
        ports.add(80);
        List<String> paths = new ArrayList<>();
        paths.add(path);
        String name = baseName(path);
        if (name != null && !name.isEmpty()) {
            String encoded;
            try {
                encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
            } catch (Exception e) {
                encoded = name;
            }
            if (!path.startsWith("/sdcard/")) {
                paths.add("/sdcard/" + encoded);
            }
            if (!path.startsWith("/tmp/")) {
                paths.add("/tmp/" + encoded);
            }
            if (!path.startsWith("/mnt/")) {
                paths.add("/mnt/sdcard/" + encoded);
                paths.add("/mnt/flash/" + encoded);
            }
        }
        VpaiUsbBridge currentBridge = bridge;
        if (currentBridge == null) {
            throw new CameraException("TCP2USB bridge is closed");
        }
        IOException last = null;
        for (int cameraPort : ports) {
            int localPort;
            try {
                localPort = currentBridge.mapPort(cameraPort);
            } catch (IOException e) {
                last = e;
                continue;
            }
            for (String candidate : paths) {
                HttpURLConnection connection = null;
                try {
                    URL url = new URL("http://127.0.0.1:" + localPort + candidate);
                    connection = (HttpURLConnection) url.openConnection();
                    connection.setConnectTimeout(5000);
                    connection.setReadTimeout(20000);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("Connection", "close");
                    int code = connection.getResponseCode();
                    if (code != HttpURLConnection.HTTP_OK) {
                        Log.w(TAG, "photo download HTTP " + code + " via camera port "
                                + cameraPort + " path=" + candidate);
                        continue;
                    }
                    try (InputStream input = connection.getInputStream()) {
                        byte[] buffer = new byte[16 * 1024];
                        int read;
                        while ((read = input.read(buffer)) >= 0) {
                            if (read > 0) {
                                out.write(buffer, 0, read);
                            }
                        }
                    }
                    out.flush();
                    Log.i(TAG, "photo downloaded via camera port " + cameraPort
                            + " path=" + candidate);
                    return;
                } catch (IOException e) {
                    last = e;
                    Log.w(TAG, "photo download failed via camera port " + cameraPort
                            + " path=" + candidate + ": " + e.getMessage());
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
            }
        }
        throw new CameraException("Не удалось скачать снимок VPai: "
                + (last == null ? "no working HTTP port" : last.getMessage()), last);
    }

    private static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String value = path;
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        int slash = value.lastIndexOf('/');
        return slash >= 0 ? value.substring(slash + 1) : value;
    }

    private void deleteRemoteFileQuietly(String filename) {
        try {
            String name = baseName(filename);
            if (name.isEmpty()) {
                return;
            }
            JSONObject fields = new JSONObject();
            JSONArray list = new JSONArray();
            JSONObject item = new JSONObject();
            item.put(VpaiCommands.FIELD_FILENAME, name);
            list.put(item);
            fields.put(VpaiCommands.FIELD_LIST, list);
            requestControl(VpaiCommands.CTRL_DELETE_FILES, fields, CONTROL_TIMEOUT_MS);
        } catch (Exception e) {
            Log.w(TAG, "temporary photo cleanup failed: " + e.getMessage());
        }
    }

    @Override
    public int getLiveWidth() {
        return liveWidth;
    }

    @Override
    public int getLiveHeight() {
        return liveHeight;
    }

    @Override
    public void close() {
        synchronized (openLock) {
            if (!opened && bridge == null) {
                return;
            }
            try {
                if (live) {
                    stopLiveView();
                }
            } catch (Exception ignored) {
            }
            live = false;
            stopKeepAlive();
            VpaiWebSocket media = mediaSocket;
            VpaiWebSocket control = controlSocket;
            mediaSocket = null;
            controlSocket = null;
            if (media != null) {
                media.close();
            }
            if (control != null) {
                control.close();
            }
            VpaiUsbBridge currentBridge = bridge;
            bridge = null;
            if (currentBridge != null) {
                currentBridge.close();
            }
            opened = false;
            mediaClosed = true;
            frames.clear();
            failAll(controlReplies, "camera closed");
            failAll(mediaReplies, "camera closed");
        }
    }

    private static void failAll(Map<?, Reply> replies, String error) {
        for (Reply reply : new ArrayList<>(replies.values())) {
            reply.fail(error);
        }
        replies.clear();
    }

    private static final class Reply {
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile JSONObject result;
        private volatile String error;

        void complete(JSONObject result) {
            if (latch.getCount() > 0) {
                this.result = result;
                latch.countDown();
            }
        }

        void fail(String error) {
            if (latch.getCount() > 0) {
                this.error = error;
                latch.countDown();
            }
        }

        JSONObject await(long timeoutMs) throws InterruptedException, CameraException {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return null;
            }
            if (result == null && error != null) {
                throw new CameraException(error);
            }
            return result;
        }
    }
}
