package ru.miacomsoft.cv60;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground keeper for the local file server and the external server link.
 * It runs independently of the USB camera, so files, remote file commands and
 * the device registration stay available without a camera.
 */
public final class FileServerService extends Service {
    public static final String ACTION_ENSURE = "ru.miacomsoft.cv60.action.ENSURE_FILES";
    public static final String ACTION_RELOAD = "ru.miacomsoft.cv60.action.RELOAD_FILES";

    private static final String TAG = "CV60-FileServer";
    private static final String CHANNEL_ID = "cv60_files";
    private static final int NOTIFICATION_ID = 6002;

    private PowerManager.WakeLock wakeLock;

    public static void ensureStarted(Context context) {
        start(context, ACTION_ENSURE);
    }

    public static void reload(Context context) {
        start(context, ACTION_RELOAD);
    }

    private static void start(Context context, String action) {
        Intent service = new Intent(context, FileServerService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(service);
        } else {
            context.startService(service);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "CV60:file-server");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat(buildNotification("Файлы и сервер доступны"));
        String action = intent == null ? ACTION_ENSURE : intent.getAction();
        if (ACTION_RELOAD.equals(action)) {
            ServerRuntime.get(this).restart();
        } else {
            ServerRuntime.get(this).start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        ServerRuntime.get(this).stop();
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
                CHANNEL_ID, "CV60 файловый сервер", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Локальные файлы, веб-сервер и внешний канал CV60");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 3, openIntent,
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
                .setPriority(Notification.PRIORITY_LOW);
        return builder.build();
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}
