package ru.miacomsoft.filemanager_android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * Foreground service that maintains the file-manager connection to the
 * configured ServerHuawei360 instance.  It does not open any inbound ports;
 * all communication is initiated by this application towards the server.
 */
public final class FileServerService extends Service {
    private static final String TAG = "FileManager-Service";
    public static final String ACTION_ENSURE = "ru.miacomsoft.filemanager.ENSURE";
    public static final String ACTION_RELOAD = "ru.miacomsoft.filemanager.RELOAD";
    public static final String ACTION_STOP = "ru.miacomsoft.filemanager.STOP";
    private static final String CHANNEL_ID = "file_server_service";
    private static final int NOTIFICATION_ID = 4201;

    private static volatile boolean sRunning;
    private FileRemoteLink link;
    private final Handler notificationHandler = new Handler(Looper.getMainLooper());
    private final Runnable notificationTask = new Runnable() {
        @Override
        public void run() {
            updateNotification();
            notificationHandler.postDelayed(this, 5000L);
        }
    };

    public static boolean isRunning() {
        return sRunning;
    }

    public static void ensureStarted(Context context) {
        Intent intent = new Intent(context, FileServerService.class)
                .setAction(ACTION_ENSURE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void reload(Context context) {
        Intent intent = new Intent(context, FileServerService.class)
                .setAction(ACTION_RELOAD);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, FileServerService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification("Запуск..."));
        sRunning = true;
        notificationHandler.postDelayed(notificationTask, 5000L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_ENSURE : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopWork();
            sRunning = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        AppSettings settings = AppSettings.load(this);
        if (!settings.fileServiceEnabled) {
            stopWork();
            sRunning = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD.equals(action) || link == null) {
            stopWork();
            link = new FileRemoteLink(this, settings);
            link.start();
            Log.i(TAG, "File link started for " + settings.deviceName
                    + " -> " + settings.commandBaseUrl);
        }
        updateNotification();
        return START_STICKY;
    }

    private void stopWork() {
        if (link != null) {
            link.stop();
            link = null;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "File Server & Access", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Соединение файлового сервера и точки доступа с сервером");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("File Server & Access")
                .setContentText(text)
                .setContentIntent(pending)
                .setOngoing(true)
                .setShowWhen(false)
                .build();
    }

    private void updateNotification() {
        String text = FileRemoteLink.getStatusText();
        if (text == null || text.isEmpty()) {
            text = "Сервис запущен";
        }
        NotificationManager manager = (NotificationManager) getSystemService(
                NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    @Override
    public void onDestroy() {
        notificationHandler.removeCallbacks(notificationTask);
        stopWork();
        sRunning = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
