package ru.miacomsoft.filemanager_android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import ru.miacomsoft.filemanager_android.remote.FsSupport;
import ru.miacomsoft.filemanager_android.scrcpy.AgentPreferences;
import ru.miacomsoft.filemanager_android.scrcpy.AgentService;

/**
 * Settings screen of the file-manager Android agent.
 *
 * <p>The application has no camera.  It registers at the configured
 * ServerHuawei360 instance, executes {@code fs_*} commands, transfers files
 * over the server, and can run the scrcpy relay agent.  Nothing listens for
 * inbound connections from arbitrary hosts—the device is a client of the one
 * server specified here.</p>
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_STORAGE = 7210;
    private static final int REQUEST_NOTIFICATIONS = 7211;

    private EditText serverHostEdit;
    private EditText controlPortEdit;
    private EditText videoPortEdit;
    private EditText deviceNameEdit;
    private EditText devicePasswordEdit;
    private EditText localAdbdPortEdit;
    private CheckBox autostartCheck;
    private CheckBox fileServiceCheck;
    private CheckBox scrcpyCheck;
    private CheckBox scrcpyAutoApproveCheck;

    private TextView serviceStatusView;
    private TextView scrcpyStatusView;
    private TextView storageStatusView;
    private TextView permissionStatusView;
    private TextView scrcpyHintView;
    private Button accessibilityButton;
    private Button allFilesButton;

    private String agentStatusDetail = "";
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            uiHandler.postDelayed(this, 2000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("File Server & Access");
        AppSettings settings = AppSettings.load(this);
        buildUi(settings);
        AgentService.setStatusListener((status, detail) -> {
            agentStatusDetail = status + (detail == null || detail.isEmpty() ? "" : " — " + detail);
            runOnUiThread(this::refreshStatus);
        });
        if (settings.serverHost != null && !settings.serverHost.isEmpty()) {
            startConfiguredServices(settings, false);
        }
        if (getIntent() != null
                && getIntent().getBooleanExtra("request_storage_permission", false)) {
            requestStoragePermissions();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("request_storage_permission", false)) {
            requestStoragePermissions();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiHandler.removeCallbacks(refreshTask);
        uiHandler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(refreshTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        AgentService.setStatusListener(null);
        uiHandler.removeCallbacks(refreshTask);
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi(AppSettings settings) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(12), dp(18), dp(24));
        scroll.addView(content);

        TextView title = new TextView(this);
        title.setText("File Server & Access — обмен файлами и доступ к устройству");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, dp(4));
        content.addView(title);
        addHint(content, "Файловый сервер и точка доступа к устройству через "
                + "ServerHuawei360; также служит scrcpy-агентом. Камера не используется.");

        addTitle(content, "Состояние");
        serviceStatusView = addText(content, "");
        scrcpyStatusView = addText(content, "");
        storageStatusView = addText(content, "");
        permissionStatusView = addText(content, "");

        addTitle(content, "Сервер и устройство");
        serverHostEdit = addEdit(content,
                "Сервер, с которым разрешено подключение (IP или имя)",
                settings.serverHost, InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_URI);
        controlPortEdit = addEdit(content,
                "Порт управления/API/scrcpy relay (обычно 8000)",
                String.valueOf(settings.controlPort), InputType.TYPE_CLASS_NUMBER);
        videoPortEdit = addEdit(content,
                "Порт регистрации устройства (обычно 9000)",
                String.valueOf(settings.videoPort), InputType.TYPE_CLASS_NUMBER);
        addHint(content,
                "Сервер использует два порта. Порт управления обслуживает API файлового "
                        + "менеджера, телеметрию и scrcpy relay. Порт регистрации — это "
                        + "видеопорт сервера; приложение не передаёт видео, а только "
                        + "поддерживает устройство в списке онлайн. Подключение к любому "
                        + "другому серверу не выполняется.");

        deviceNameEdit = addEdit(content, "Имя устройства в сервере",
                settings.deviceName, InputType.TYPE_CLASS_TEXT);
        devicePasswordEdit = addEdit(content,
                "Пароль устройства (вводится в Windows-клиенте)",
                settings.devicePassword, InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        Button generatePassword = addButton(content, "Сгенерировать новый пароль");
        generatePassword.setOnClickListener(v -> {
            String password = AppSettings.generatePassword();
            devicePasswordEdit.setText(password);
            toast("Новый пароль сгенерирован. Сохраните настройки.");
        });

        autostartCheck = addCheck(content,
                "Автозапуск после перезагрузки устройства", settings.autostart);
        fileServiceCheck = addCheck(content,
                "Запускать файловый сервис", settings.fileServiceEnabled);
        scrcpyCheck = addCheck(content,
                "Разрешить scrcpy / удалённое управление", settings.scrcpyEnabled);
        localAdbdPortEdit = addEdit(content,
                "Локальный порт adbd для scrcpy (обычно 5555)",
                String.valueOf(settings.scrcpyLocalAdbdPort), InputType.TYPE_CLASS_NUMBER);
        scrcpyAutoApproveCheck = addCheck(content,
                "Автоматически разрешать запросы scrcpy-клиента",
                settings.scrcpyAutoApprove);

        Button save = new Button(this);
        save.setText("СОХРАНИТЬ И ПОДКЛЮЧИТЬ");
        save.setTextSize(16);
        save.setOnClickListener(v -> saveSettings());
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveParams.topMargin = dp(16);
        content.addView(save, saveParams);

        addTitle(content, "Разрешения и доступ к устройству");
        allFilesButton = addButton(content, "Разрешить доступ к файлам");
        allFilesButton.setOnClickListener(v -> requestFileAccess());
        Button notificationsButton = addButton(content, "Разрешить уведомления");
        notificationsButton.setOnClickListener(v -> requestNotificationPermission());
        accessibilityButton = addButton(content,
                "Включить автоподтверждение разрешений");
        accessibilityButton.setOnClickListener(v -> enableAutoConfirm());
        Button batteryButton = addButton(content,
                "Отключить оптимизацию батареи для приложения");
        batteryButton.setOnClickListener(v -> requestIgnoreBatteryOptimization());
        Button rootButton = addButton(content,
                "Выдать разрешения через root (файлы, уведомления, accessibility)");
        rootButton.setOnClickListener(v -> grantPermissionsWithRoot());
        Button adbButton = addButton(content, "Включить ADB/scrcpy (порт adbd)");
        adbButton.setOnClickListener(v -> showEnableAdbDialog());
        scrcpyHintView = addText(content, "");

        addHint(content,
                "Android сам спрашивает доступ к файлам при первом запуске. Включите "
                        + "сервис автоподтверждения один раз — дальше он нажимает «Разрешить» "
                        + "в системных диалогах. Для scrcpy включите отладку по сети; кнопка "
                        + "пытается сделать это через root, а без root открывает системные "
                        + "настройки.");

        addTitle(content, "Порядок настройки");
        addHint(content,
                "1. Укажите сервер, порты, имя и пароль, включите файловый сервис и scrcpy. "
                        + "2. Выдайте доступ к файлам и уведомлениям. 3. Включите "
                        + "автоподтверждение и при необходимости ADB. 4. Нажмите «Сохранить "
                        + "и подключить». Windows-клиент ServerHuawei360 увидит это устройство "
                        + "в файловом менеджере.");

        setContentView(scroll);
        refreshStatus();
    }

    private void refreshStatus() {
        String fileState = FileServerService.isRunning()
                ? "запущен; " + FileRemoteLink.getStatusText()
                : "остановлен";
        if (serviceStatusView != null) {
            serviceStatusView.setText("Файловый сервис: " + fileState);
        }
        if (scrcpyStatusView != null) {
            String detail = agentStatusDetail == null || agentStatusDetail.isEmpty()
                    ? "" : " (" + agentStatusDetail + ")";
            scrcpyStatusView.setText("Scrcpy-агент: "
                    + (AgentService.isRunning() ? "запущен" : "остановлен") + detail);
        }
        AppSettings settings = AppSettings.load(this);
        try {
            JSONObject access = FsSupport.permissionStatus(this);
            String storage = "Память: чтение=" + (access.optBoolean("read") ? "да" : "нет")
                    + ", запись=" + (access.optBoolean("write") ? "да" : "нет");
            if (!access.optBoolean("legacyStorage")) {
                storage += ", все файлы=" + (access.optBoolean("allFiles") ? "да" : "нет");
            }
            if (storageStatusView != null) {
                storageStatusView.setText(storage);
            }
        } catch (Exception e) {
            if (storageStatusView != null) {
                storageStatusView.setText("Память: ошибка проверки");
            }
        }
        boolean notifications = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        boolean battery = Build.VERSION.SDK_INT < 23
                || ((PowerManager) getSystemService(POWER_SERVICE))
                .isIgnoringBatteryOptimizations(getPackageName());
        if (permissionStatusView != null) {
            permissionStatusView.setText("Автоподтверждение="
                    + (AutoConfirmService.isEnabled(this) ? "включено" : "выключено")
                    + ", уведомления=" + (notifications ? "да" : "нет")
                    + ", батарея без ограничений=" + (battery ? "да" : "нет"));
        }
        if (accessibilityButton != null) {
            accessibilityButton.setText(AutoConfirmService.isEnabled(this)
                    ? "Автоподтверждение разрешений включено"
                    : "Включить автоподтверждение разрешений");
        }
        if (allFilesButton != null) {
            boolean legacy = getApplicationInfo().targetSdkVersion < 30;
            allFilesButton.setText(legacy
                    ? "Запросить доступ к памяти (чтение/запись)"
                    : "Разрешить доступ ко всем файлам");
        }
        if (scrcpyHintView != null) {
            String hint = "ADB-порт " + settings.scrcpyLocalAdbdPort
                    + " — кнопка «Включить ADB/scrcpy» проверит и откроет его.";
            if (settings.scrcpyEnabled && settings.serverHost.isEmpty()) {
                hint = "Для scrcpy укажите сервер.";
            }
            scrcpyHintView.setText(hint);
        }
    }

    // ------------------------------------------------------------------
    // Save / service control
    // ------------------------------------------------------------------

    private void saveSettings() {
        String host = AppSettings.normalizeHost(serverHostEdit.getText().toString());
        if (host.isEmpty()) {
            toast("Укажите сервер, с которым разрешено подключение");
            return;
        }
        int controlPort = parsePort(controlPortEdit, "Порт управления");
        if (controlPort < 0) {
            return;
        }
        int videoPort = parsePort(videoPortEdit, "Порт регистрации");
        if (videoPort < 0) {
            return;
        }
        int adbdPort = parsePort(localAdbdPortEdit, "Локальный порт adbd");
        if (adbdPort < 0) {
            return;
        }
        String deviceName = deviceNameEdit.getText().toString().trim();
        if (deviceName.isEmpty()) {
            deviceName = AppSettings.defaultDeviceName(this);
        }
        if (deviceName.length() > 80) {
            toast("Имя устройства слишком длинное (до 80 символов)");
            return;
        }
        String password = devicePasswordEdit.getText().toString().trim();
        if (password.isEmpty()) {
            toast("Укажите пароль устройства");
            return;
        }
        SharedPreferences.Editor editor = getSharedPreferences(AppSettings.PREFS, MODE_PRIVATE).edit();
        editor.putString(AppSettings.KEY_SERVER_HOST, host);
        editor.putInt(AppSettings.KEY_CONTROL_PORT, controlPort);
        editor.putInt(AppSettings.KEY_VIDEO_PORT, videoPort);
        editor.putString(AppSettings.KEY_DEVICE_NAME, deviceName);
        editor.putString(AppSettings.KEY_DEVICE_PASSWORD, password);
        editor.putBoolean(AppSettings.KEY_DEVICE_PASSWORD_SET, true);
        editor.putBoolean(AppSettings.KEY_AUTOSTART, autostartCheck.isChecked());
        editor.putBoolean(AppSettings.KEY_FILE_SERVICE, fileServiceCheck.isChecked());
        editor.putBoolean(AppSettings.KEY_SCRCPY_ENABLED, scrcpyCheck.isChecked());
        editor.putInt(AppSettings.KEY_SCRCPY_LOCAL_ADBD_PORT, adbdPort);
        editor.putBoolean(AppSettings.KEY_SCRCPY_AUTO_APPROVE,
                scrcpyAutoApproveCheck.isChecked());
        editor.apply();

        AppSettings updated = AppSettings.load(this);
        syncAgentPreferences(updated, updated.scrcpyEnabled);
        if (updated.scrcpyEnabled) {
            if (AgentService.isRunning()) {
                AgentService.requestStop(this);
                uiHandler.postDelayed(() -> AgentService.requestStart(this), 900L);
            } else {
                AgentService.requestStart(this);
            }
        } else if (AgentService.isRunning()) {
            AgentService.requestStop(this);
        }
        if (updated.fileServiceEnabled && updated.isFileServiceConfigured()) {
            FileServerService.reload(this);
        } else {
            FileServerService.stop(this);
        }
        if (updated.scrcpyEnabled) {
            ensureAdbAsync(updated.scrcpyLocalAdbdPort);
        }
        toast("Настройки сохранены. Устройство подключается к " + host + ":"
                + controlPort + ".");
        requestRuntimePermissions();
        refreshStatus();
    }

    private void syncAgentPreferences(AppSettings settings, boolean autoConnect) {
        AgentPreferences prefs = AgentPreferences.of(this);
        prefs.setRelayHost(settings.serverHost);
        prefs.setRelayPort(settings.controlPort);
        prefs.setDeviceName(settings.deviceName);
        prefs.setDevicePassword(settings.devicePassword);
        prefs.setLocalAdbdPort(settings.scrcpyLocalAdbdPort);
        prefs.setAutoApprove(settings.scrcpyAutoApprove);
        prefs.setAutostart(settings.autostart);
        prefs.setAutoConnect(autoConnect);
    }

    private void startConfiguredServices(AppSettings settings, boolean restartAgent) {
        if (!settings.serverHost.isEmpty()) {
            syncAgentPreferences(settings, settings.scrcpyEnabled);
        }
        if (settings.fileServiceEnabled && settings.isFileServiceConfigured()) {
            if (FileServerService.isRunning()) {
                FileServerService.reload(this);
            } else {
                FileServerService.ensureStarted(this);
            }
        }
        if (settings.scrcpyEnabled && settings.isScrcpyConfigured()) {
            ensureAdbAsync(settings.scrcpyLocalAdbdPort);
            if (restartAgent && AgentService.isRunning()) {
                AgentService.requestStop(this);
                uiHandler.postDelayed(() -> AgentService.requestStart(this), 900L);
            } else if (!AgentService.isRunning()) {
                AgentService.requestStart(this);
            }
        }
    }

    private void ensureAdbAsync(int port) {
        new Thread(() -> {
            if (SystemAccess.isTcpPortOpen(port)) {
                if (SystemAccess.hasRoot()) {
                    SystemAccess.persistAdbTcpPort(port);
                }
                return;
            }
            if (!SystemAccess.hasRoot()) {
                return;
            }
            if (SystemAccess.enableAdbTcp(port)) {
                runOnUiThread(this::refreshStatus);
            }
        }, "fm-auto-adb").start();
    }

    // ------------------------------------------------------------------
    // Permissions
    // ------------------------------------------------------------------

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 23
                && (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQUEST_STORAGE);
        }
    }

    private void requestStoragePermissions() {
        requestRuntimePermissions();
        if (getApplicationInfo().targetSdkVersion >= 30 && Build.VERSION.SDK_INT >= 30
                && !Environment.isExternalStorageManager()) {
            openAllFilesSettings();
        }
    }

    private void requestFileAccess() {
        boolean legacy = getApplicationInfo().targetSdkVersion < 30;
        if (Build.VERSION.SDK_INT >= 23
                && (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQUEST_STORAGE);
            return;
        }
        if (!legacy && Build.VERSION.SDK_INT >= 30
                && !Environment.isExternalStorageManager()) {
            openAllFilesSettings();
            return;
        }
        toast("Доступ к памяти уже разрешён");
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            toast("Уведомления не требуют отдельного разрешения");
            return;
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            toast("Уведомления уже разрешены");
            return;
        }
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQUEST_NOTIFICATIONS);
    }

    private void openAllFilesSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (RuntimeException ignored) {
                toast("Настройки доступа ко всем файлам недоступны на этом устройстве");
            }
        }
    }

    private void enableAutoConfirm() {
        if (AutoConfirmService.isEnabled(this)) {
            toast("Автоподтверждение уже включено");
            return;
        }
        new Thread(() -> {
            boolean success = SystemAccess.hasRoot() && SystemAccess.enableAccessibility(this);
            runOnUiThread(() -> {
                refreshStatus();
                if (success) {
                    toast("Автоподтверждение разрешений включено через root");
                } else {
                    toast("Включите службу «File Server & Access» в специальных возможностях");
                    openAccessibilitySettings();
                }
            });
        }, "fm-enable-accessibility").start();
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (RuntimeException e) {
            toast("Откройте «Специальные возможности» в настройках вручную");
        }
    }

    private void grantPermissionsWithRoot() {
        new Thread(() -> {
            boolean success = SystemAccess.hasRoot() && SystemAccess.grantAll(this);
            runOnUiThread(() -> {
                refreshStatus();
                toast(success
                        ? "Разрешения и автоподтверждение выданы через root"
                        : "Root недоступен — используйте системные настройки разрешений");
            });
        }, "fm-root-grant").start();
    }

    private void requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            toast("Откройте настройки батареи для приложения вручную");
        }
    }

    // ------------------------------------------------------------------
    // ADB / scrcpy
    // ------------------------------------------------------------------

    private void showEnableAdbDialog() {
        new AlertDialog.Builder(this)
                .setTitle("ADB по сети")
                .setMessage("Для scrcpy демон adbd должен слушать TCP-порт (обычно 5555). "
                        + "Попробовать включить его через root? Если root недоступен, "
                        + "откроются системные настройки отладки.")
                .setPositiveButton("Включить (root)", (d, w) -> tryEnableAdbTcp())
                .setNeutralButton("Настройки отладки", (d, w) -> openDeveloperSettings())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void openDeveloperSettings() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    startActivity(new Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"));
                    return;
                } catch (RuntimeException ignored) {
                }
            }
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (RuntimeException e) {
            toast("Откройте настройки разработчика вручную и включите отладку");
        }
    }

    private void tryEnableAdbTcp() {
        int port;
        try {
            port = Integer.parseInt(localAdbdPortEdit.getText().toString().trim());
            if (port < 1 || port > 65535) {
                port = AppSettings.DEFAULT_LOCAL_ADBD_PORT;
            }
        } catch (NumberFormatException e) {
            port = AppSettings.DEFAULT_LOCAL_ADBD_PORT;
        }
        final int adbdPort = port;
        new Thread(() -> {
            boolean rooted = SystemAccess.hasRoot();
            boolean enabled = rooted && SystemAccess.enableAdbTcp(adbdPort);
            runOnUiThread(() -> {
                refreshStatus();
                if (enabled) {
                    toast("ADB TCP включён на порту " + adbdPort);
                } else if (!rooted) {
                    toast("Root недоступен — включите отладку по Wi‑Fi в настройках");
                    openDeveloperSettings();
                } else {
                    toast("ADB TCP не открылся; проверьте настройки отладки");
                }
            });
        }, "fm-enable-adb").start();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshStatus();
        if (requestCode == REQUEST_STORAGE) {
            boolean granted = grantResults.length > 0;
            for (int result : grantResults) {
                if (result != PackageManager.PERMISSION_GRANTED) {
                    granted = false;
                    break;
                }
            }
            toast(granted ? "Доступ к памяти разрешён"
                    : "Доступ к памяти не выдан");
        } else if (requestCode == REQUEST_NOTIFICATIONS) {
            toast(grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED
                    ? "Уведомления разрешены" : "Уведомления не разрешены");
        }
    }

    private int parsePort(EditText edit, String name) {
        try {
            int value = Integer.parseInt(edit.getText().toString().trim());
            if (value >= 1 && value <= 65535) {
                return value;
            }
        } catch (NumberFormatException ignored) {
        }
        toast(name + " должен быть числом 1–65535");
        return -1;
    }

    private Button addButton(LinearLayout parent, String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(15);
        button.setAllCaps(false);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        parent.addView(button, params);
        return button;
    }

    private TextView addText(LinearLayout parent, String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(13);
        view.setAlpha(0.9f);
        view.setPadding(0, dp(2), 0, dp(4));
        parent.addView(view);
        return view;
    }

    private void addTitle(LinearLayout parent, String text) {
        TextView title = new TextView(this);
        title.setText(text);
        title.setTextSize(18);
        title.setPadding(0, dp(14), 0, dp(6));
        parent.addView(title);
    }

    private void addHint(LinearLayout parent, String text) {
        TextView hint = new TextView(this);
        hint.setText(text);
        hint.setTextSize(12);
        hint.setAlpha(0.75f);
        hint.setPadding(0, dp(2), 0, dp(4));
        parent.addView(hint);
    }

    private CheckBox addCheck(LinearLayout parent, String text, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        box.setTextSize(16);
        box.setChecked(checked);
        box.setPadding(0, dp(6), 0, dp(6));
        parent.addView(box);
        return box;
    }

    private EditText addEdit(LinearLayout parent, String hint, String value, int inputType) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextSize(14);
        label.setPadding(0, dp(8), 0, 0);
        parent.addView(label);
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setTextSize(16);
        edit.setInputType(inputType);
        edit.setText(value == null ? "" : value);
        edit.setGravity(Gravity.START);
        parent.addView(edit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return edit;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
