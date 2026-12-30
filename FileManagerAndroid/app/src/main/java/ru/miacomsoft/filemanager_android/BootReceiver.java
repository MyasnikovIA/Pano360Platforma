package ru.miacomsoft.filemanager_android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import ru.miacomsoft.filemanager_android.scrcpy.AgentPreferences;
import ru.miacomsoft.filemanager_android.scrcpy.AgentService;

/**
 * Starts the file-manager connection and, when enabled, the scrcpy relay
 * agent after boot or after an application update.
 */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "FileManager-Boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !"com.htc.intent.action.QUICKBOOT_POWERON".equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        AppSettings settings = AppSettings.load(context);
        if (!settings.autostart || settings.serverHost.isEmpty()) {
            return;
        }
        try {
            if (settings.fileServiceEnabled && settings.isFileServiceConfigured()) {
                FileServerService.ensureStarted(context);
            }
        } catch (Throwable t) {
            Log.w(TAG, "file service start failed", t);
        }
        try {
            if (settings.scrcpyEnabled && settings.isScrcpyConfigured()) {
                AgentPreferences prefs = AgentPreferences.of(context);
                prefs.setRelayHost(settings.serverHost);
                prefs.setRelayPort(settings.controlPort);
                prefs.setDeviceName(settings.deviceName);
                prefs.setDevicePassword(settings.devicePassword);
                prefs.setLocalAdbdPort(settings.scrcpyLocalAdbdPort);
                prefs.setAutoApprove(settings.scrcpyAutoApprove);
                prefs.setAutoConnect(true);
                prefs.setAutostart(true);
                AgentService.requestStart(context);
                final int adbdPort = settings.scrcpyLocalAdbdPort;
                new Thread(() -> {
                    if (!SystemAccess.isTcpPortOpen(adbdPort)
                            && SystemAccess.hasRoot()) {
                        SystemAccess.enableAdbTcp(adbdPort);
                    } else if (SystemAccess.hasRoot()) {
                        SystemAccess.persistAdbTcpPort(adbdPort);
                    }
                }, "fm-boot-adb").start();
            }
        } catch (Throwable t) {
            Log.w(TAG, "scrcpy agent start failed", t);
        }
    }
}
