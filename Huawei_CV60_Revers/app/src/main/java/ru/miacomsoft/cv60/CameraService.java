package ru.miacomsoft.cv60;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import ru.miacomsoft.cv60.camera.CameraDevices;

/**
 * Foreground keeper for the camera session.  The actual session is owned by
 * {@link CameraRuntime}; this service prevents the process from being frozen
 * while the app is in the background and lets the camera/browser/remote
 * connection continue.
 */
public final class CameraService extends Service {
    public static final String ACTION_ENSURE = "ru.miacomsoft.cv60.action.ENSURE";
    public static final String ACTION_STOP = "ru.miacomsoft.cv60.action.STOP_CAMERA";
    private static final String CHANNEL_ID = "cv60_camera";
    private static final int NOTIFICATION_ID = 6001;

    private UsbManager usbManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable retryEnsure = this::ensureCamera;
    private BroadcastReceiver usbReceiver;
    private boolean receiverRegistered;
    private boolean permissionActivityRequested;
    private boolean awaitingStart;
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "CV60:camera-runtime");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        registerUsbReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_ENSURE : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            CameraRuntime.get(this).stop(false);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundCompat(buildNotification("Запуск камеры"));
        awaitingStart = true;
        ensureCamera();
        return START_STICKY;
    }

    private void ensureCamera() {
        CameraRuntime runtime = CameraRuntime.get(this);
        UsbDevice device = usbManager == null ? null : CameraDevices.findCamera(usbManager);
        if (device == null) {
            if (runtime.isSessionRunning()) {
                runtime.stop(false);
            }
            awaitingStart = false;
            updateNotification("Камера не найдена");
            return;
        }
        if (runtime.isSessionRunning()) {
            UsbDevice active = runtime.getSessionDevice();
            if (active != null && !CameraDevices.isSame(active, device)) {
                updateNotification("Переключение камеры...");
                awaitingStart = true;
                runtime.stop(false);
                scheduleEnsure(300L);
                return;
            }
            awaitingStart = false;
            permissionActivityRequested = false;
            updateNotification("Камера работает");
            return;
        }
        if (runtime.isStopping()) {
            updateNotification("Остановка камеры...");
            if (awaitingStart) {
                scheduleEnsure(300L);
            }
            return;
        }
        if (!usbManager.hasPermission(device)) {
            awaitingStart = true;
            updateNotification("Ожидание USB-разрешения");
            launchPermissionActivity();
            return;
        }
        permissionActivityRequested = false;
        awaitingStart = false;
        boolean started = runtime.startSession(device, CameraRuntime.DEFAULT_LIVE_SETTING,
                null, null, false);
        if (!started) {
            awaitingStart = true;
            scheduleEnsure(300L);
        }
        updateNotification("Камера работает");
    }

    private void scheduleEnsure(long delayMs) {
        handler.removeCallbacks(retryEnsure);
        handler.postDelayed(retryEnsure, delayMs);
    }

    private void launchPermissionActivity() {
        if (permissionActivityRequested) {
            return;
        }
        permissionActivityRequested = true;
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(intent);
        } catch (RuntimeException ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "CV60 камера", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Камера, веб-сервер и удалённый канал CV60");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stopIntent = new Intent(this, CameraService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        AppSettings settings = AppSettings.load(this);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("CV60 · " + settings.deviceName)
                .setContentText(text)
                .setContentIntent(openPending)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW)
                .addAction(0, "Остановить", stopPending);
        return builder.build();
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            startForeground(NOTIFICATION_ID, notification, types);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String text) {
        try {
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildNotification(text));
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void registerUsbReceiver() {
        if (receiverRegistered) {
            return;
        }
        usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
                    permissionActivityRequested = false;
                    awaitingStart = true;
                    handler.postDelayed(retryEnsure, 200L);
                    ensureCamera();
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                    UsbDevice detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    CameraRuntime runtime = CameraRuntime.get(CameraService.this);
                    UsbDevice active = runtime.getSessionDevice();
                    if (active != null && (detached == null
                            || CameraDevices.isSame(active, detached))) {
                        awaitingStart = true;
                        runtime.stop(false);
                    }
                    updateNotification("Камера отключена");
                    handler.postDelayed(retryEnsure, 300L);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        registerReceiver(usbReceiver, filter);
        receiverRegistered = true;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(retryEnsure);
        if (receiverRegistered && usbReceiver != null) {
            try {
                unregisterReceiver(usbReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            receiverRegistered = false;
            usbReceiver = null;
        }
        if (wakeLock != null) {
            if (wakeLock.isHeld()) {
                wakeLock.release();
            }
            wakeLock = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
