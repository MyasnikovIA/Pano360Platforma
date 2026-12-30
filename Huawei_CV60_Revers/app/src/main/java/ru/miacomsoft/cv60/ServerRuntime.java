package ru.miacomsoft.cv60;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;

import ru.miacomsoft.cv60.camera.CameraSession;
import ru.miacomsoft.cv60.remote.RemoteLink;
import ru.miacomsoft.cv60.streaming.HttpH264Server;
import ru.miacomsoft.cv60.storage.StorageConfig;

/**
 * Process-wide device server.  It owns the local file server and the external
 * server link independently of the USB camera, so files and remote commands
 * stay available when no camera is connected.
 */
public final class ServerRuntime {
    private static final String TAG = "CV60-ServerRuntime";

    private static ServerRuntime instance;

    private final Context context;
    private final Object lock = new Object();

    private boolean started;
    private File mediaDirectory;
    private HttpH264Server fileServer;
    private RemoteLink remoteLink;
    private CameraSession cameraSession;
    private int serverPort = -1;

    private ServerRuntime(Context context) {
        this.context = context.getApplicationContext();
    }

    public static synchronized ServerRuntime get(Context context) {
        if (instance == null) {
            instance = new ServerRuntime(context);
        }
        return instance;
    }

    public void start() {
        synchronized (lock) {
            startLocked();
        }
    }

    public void stop() {
        synchronized (lock) {
            stopLocked();
        }
    }

    /**
     * Applies changed settings (storage folder, local HTTP server,
     * external server address) without requiring an app restart.
     */
    public void restart() {
        synchronized (lock) {
            CameraSession active = cameraSession;
            stopLocked();
            startLocked();
            if (active != null) {
                cameraSession = active;
                if (remoteLink != null) {
                    remoteLink.setSession(active);
                }
            }
        }
    }

    private void startLocked() {
        if (started) {
            return;
        }
        started = true;
        AppSettings settings = AppSettings.load(context);
        try {
            StorageConfig.Root root = StorageConfig.resolve(context, settings);
            mediaDirectory = root.directory;
        } catch (RuntimeException e) {
            Log.w(TAG, "Storage resolve failed", e);
            mediaDirectory = new File(context.getFilesDir(), "HuaweiCV60");
            //noinspection ResultOfMethodCallIgnored
            mediaDirectory.mkdirs();
        }
        if (settings.localServerEnabled) {
            try {
                fileServer = new HttpH264Server(mediaDirectory, context.getAssets());
                fileServer.start();
                serverPort = fileServer.getPort();
                Log.i(TAG, "file server started on port " + serverPort);
            } catch (IOException e) {
                Log.w(TAG, "HTTP file server did not start", e);
                fileServer = null;
                serverPort = -1;
            }
        }
        if (settings.remoteClientEnabled) {
            RemoteLink link = new RemoteLink(context, settings, mediaDirectory, null);
            link.setFileServerPort(serverPort);
            link.start();
            remoteLink = link;
            if (cameraSession != null) {
                link.setSession(cameraSession);
            }
            Log.i(TAG, "external server link started for " + settings.deviceName
                    + " -> " + settings.videoHost + ":" + settings.videoPort);
        }
    }

    private void stopLocked() {
        if (!started && fileServer == null && remoteLink == null) {
            cameraSession = null;
            return;
        }
        started = false;
        RemoteLink link = remoteLink;
        HttpH264Server server = fileServer;
        remoteLink = null;
        fileServer = null;
        serverPort = -1;
        cameraSession = null;
        if (link != null) {
            link.stop();
        }
        if (server != null) {
            server.close();
        }
        mediaDirectory = null;
    }

    public void setCameraSession(CameraSession session) {
        synchronized (lock) {
            cameraSession = session;
            if (remoteLink != null) {
                remoteLink.setSession(session);
            }
        }
    }

    public void clearCameraSession(CameraSession session) {
        synchronized (lock) {
            if (cameraSession != session) {
                return;
            }
            cameraSession = null;
            if (remoteLink != null) {
                remoteLink.setSession(null);
            }
        }
    }

    public void publishFrame(byte[] frame, boolean keyFrame) {
        HttpH264Server server;
        synchronized (lock) {
            server = fileServer;
        }
        if (server != null && frame != null && frame.length > 0) {
            try {
                server.publishFrame(frame, keyFrame);
            } catch (RuntimeException e) {
                Log.w(TAG, "HTTP publish failed", e);
            }
        }
    }

    public int getServerPort() {
        synchronized (lock) {
            return serverPort;
        }
    }

    public File getMediaDirectory() {
        synchronized (lock) {
            return mediaDirectory;
        }
    }

    public RemoteLink getRemoteLink() {
        synchronized (lock) {
            return remoteLink;
        }
    }
}
