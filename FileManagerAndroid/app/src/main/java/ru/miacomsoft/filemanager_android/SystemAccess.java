package ru.miacomsoft.filemanager_android;

import android.content.Context;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/**
 * Optional privileged helpers.  All of them are best-effort: if the device is
 * not rooted the UI falls back to the regular Android settings screens.
 */
final class SystemAccess {
    private SystemAccess() {
    }

    static boolean hasRoot() {
        return runRoot("id", 3) == 0;
    }

    static boolean grantAll(Context context) {
        String pkg = context.getPackageName();
        String component = pkg + "/" + AutoConfirmService.class.getName();
        String command = "pm grant " + pkg + " android.permission.READ_EXTERNAL_STORAGE; "
                + "pm grant " + pkg + " android.permission.WRITE_EXTERNAL_STORAGE; "
                + "pm grant " + pkg + " android.permission.POST_NOTIFICATIONS; "
                + "appops set " + pkg + " MANAGE_EXTERNAL_STORAGE allow; "
                + "settings put secure accessibility_enabled 1; "
                + "cur=$(settings get secure enabled_accessibility_services); "
                + "if [ -z \"$cur\" ] || [ \"$cur\" = \"null\" ]; then cur=\"" + component + "\"; "
                + "else case \":$cur:\" in *\":\"" + component + "\":\"*) ;; "
                + "*) cur=\"$cur:" + component + "\";; esac; fi; "
                + "settings put secure enabled_accessibility_services \"$cur\"";
        return runRoot(command, 8) == 0;
    }

    static boolean enableAccessibility(Context context) {
        String pkg = context.getPackageName();
        String component = pkg + "/" + AutoConfirmService.class.getName();
        String command = "settings put secure accessibility_enabled 1; "
                + "cur=$(settings get secure enabled_accessibility_services); "
                + "if [ -z \"$cur\" ] || [ \"$cur\" = \"null\" ]; then cur=\"" + component + "\"; "
                + "else case \":$cur:\" in *\":\"" + component + "\":\"*) ;; "
                + "*) cur=\"$cur:" + component + "\";; esac; fi; "
                + "settings put secure enabled_accessibility_services \"$cur\"";
        return runRoot(command, 6) == 0;
    }

    static boolean enableAdbTcp(int port) {
        String command = "setprop service.adb.tcp.port " + port
                + "; setprop persist.adb.tcp.port " + port
                + "; stop adbd; start adbd";
        if (runRoot(command, 10) != 0) {
            return false;
        }
        try {
            Thread.sleep(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return isTcpPortOpen(port);
    }

    static boolean persistAdbTcpPort(int port) {
        String command = "setprop service.adb.tcp.port " + port
                + "; setprop persist.adb.tcp.port " + port;
        return runRoot(command, 5) == 0;
    }

    static boolean isTcpPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int runRoot(String command, int timeoutSeconds) {
        // Two su dialects are common on Android TV boxes:
        //   util-linux/toolbox su: su [WHO [COMMAND...]]
        //   SuperSU/Magisk:        su -c COMMAND
        String[][] variants = {
                {"su", "0", "sh", "-c", command},
                {"su", "-c", command}
        };
        for (String[] argv : variants) {
            Process process = null;
            try {
                process = Runtime.getRuntime().exec(argv);
                boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                if (finished) {
                    return process.exitValue();
                }
            } catch (Exception ignored) {
            } finally {
                if (process != null) {
                    try {
                        process.destroy();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return -1;
    }
}
