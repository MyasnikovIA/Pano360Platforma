package ru.miacomsoft.filemanager_android;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Automatically confirms Android permission dialogs belonging to this
 * application: storage, notifications, "all files access", battery
 * optimisation and—when a scrcpy/ADB client connects—the USB-debugging
 * authorisation prompt.
 *
 * <p>The service must be enabled once by the user in system accessibility
 * settings (or by the root helper in MainActivity).</p>
 */
public final class AutoConfirmService extends AccessibilityService {
    private static final String TAG = "FileManager-AutoConfirm";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean scanScheduled;

    public static boolean isEnabled(Context context) {
        String enabled = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) {
            return false;
        }
        String pkg = context.getPackageName();
        String full = pkg + "/" + AutoConfirmService.class.getName();
        String shortName = pkg + "/." + AutoConfirmService.class.getSimpleName();
        for (String item : enabled.split(":")) {
            if (item.equalsIgnoreCase(full) || item.equalsIgnoreCase(shortName)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        scheduleScan();
    }

    private void scheduleScan() {
        if (scanScheduled) {
            return;
        }
        scanScheduled = true;
        handler.postDelayed(() -> {
            scanScheduled = false;
            try {
                scanAndClick();
            } catch (Throwable t) {
                Log.w(TAG, "scan failed", t);
            }
        }, 300L);
    }

    private void scanAndClick() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        String pkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
        String appLabel = getString(R.string.app_name);

        // Never operate on the application's own UI.
        if (getPackageName().equals(pkg)) {
            return;
        }

        // ADB authorisation dialog.  It has no app label; it is shown by
        // SystemUI when a scrcpy/ADB connection is first authorised.
        if (hasText(root, "Allow USB debugging")
                || hasText(root, "Разрешить отладку по USB")
                || (hasText(root, "USB debugging") && hasText(root, "Allow"))) {
            if (clickButtonByText(root, "Always allow from this computer")
                    || clickButtonByText(root, "Всегда разрешать с этого компьютера")
                    || clickButtonByText(root, "Allow")
                    || clickButtonByText(root, "Разрешить")) {
                Log.i(TAG, "Confirmed USB debugging authorization");
            }
            return;
        }

        // The Settings page for "all files access" may expose a toggle
        // labelled with the app name.
        boolean allFilesPage = hasText(root, appLabel)
                && (hasText(root, "manage all files")
                || hasText(root, "всем файлам")
                || hasText(root, "All files access")
                || hasText(root, "Доступ ко всем файлам"));
        if (allFilesPage) {
            if (clickAllFilesToggle(root) || clickButtonByText(root, "Allow")
                    || clickButtonByText(root, "Разрешить")
                    || clickButtonByText(root, "Allow access")) {
                Log.i(TAG, "Confirmed all-files access");
            }
            return;
        }

        // Only confirm dialogs that mention this application's label.
        if (!hasText(root, appLabel)) {
            return;
        }
        boolean systemDialog = pkg.contains("permissioncontroller")
                || pkg.equals("com.android.systemui")
                || pkg.contains("settings")
                || pkg.equals("com.google.android.settings")
                || pkg.contains("packageinstaller");
        if (!systemDialog) {
            return;
        }

        // Prefer "While using the app" so Android remembers the choice.
        boolean clicked = clickButtonByText(root, "While using the app")
                || clickButtonByText(root, "Allow only while using the app")
                || clickButtonByText(root, "При использовании приложения")
                || clickButtonByText(root, "Разрешить только при использовании приложения")
                || clickButtonByText(root, "Allow")
                || clickButtonByText(root, "Разрешить")
                || clickButtonByText(root, "OK")
                || clickButtonByText(root, "ОК");
        if (clicked) {
            Log.i(TAG, "Confirmed permission dialog for " + appLabel);
        }
    }

    private boolean clickAllFilesToggle(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes =
                root.findAccessibilityNodeInfosByText("Allow access to manage all files");
        if (nodes == null || nodes.isEmpty()) {
            nodes = root.findAccessibilityNodeInfosByText("Разрешить доступ ко всем файлам");
        }
        if (nodes == null) {
            return false;
        }
        for (AccessibilityNodeInfo node : nodes) {
            AccessibilityNodeInfo current = node;
            for (int i = 0; i < 3 && current != null; i++) {
                if (current.isCheckable()) {
                    if (!current.isChecked()) {
                        current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    }
                    return true;
                }
                if (current.isClickable()) {
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    return true;
                }
                current = current.getParent();
            }
        }
        return false;
    }

    private boolean hasText(AccessibilityNodeInfo root, String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        List<AccessibilityNodeInfo> nodes =
                root.findAccessibilityNodeInfosByText(text);
        return nodes != null && !nodes.isEmpty();
    }

    private boolean clickButtonByText(AccessibilityNodeInfo root, String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(text);
        if (nodes == null || nodes.isEmpty()) {
            return false;
        }
        for (AccessibilityNodeInfo node : nodes) {
            CharSequence label = node.getText();
            if (label == null || !text.equalsIgnoreCase(label.toString().trim())) {
                continue;
            }
            if (clickNodeOrParent(node)) {
                return true;
            }
        }
        return false;
    }

    private static boolean clickNodeOrParent(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int i = 0; i < 3 && current != null; i++) {
            if (current.isClickable() && current.isEnabled()) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            current = current.getParent();
        }
        return false;
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted");
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        setServiceInfo(info);
        Log.i(TAG, "Accessibility service connected");
        handler.postDelayed(this::scanAndClick, 300L);
        handler.postDelayed(this::scanAndClick, 1200L);
        handler.postDelayed(this::scanAndClick, 3000L);
    }
}
