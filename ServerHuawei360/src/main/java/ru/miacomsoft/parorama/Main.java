package ru.miacomsoft.parorama;

import javax.swing.SwingUtilities;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

import ru.miacomsoft.scrcpy.server.RelayServer;
import ru.miacomsoft.scrcpy.server.ServerConfig;

public final class Main {
    public static void main(String[] args) {
        // Порт управления: HTTP/API/файлы/телеметрия/Scrcpy relay.
        int httpPort = 8000;
        // Видео-порт: приём видео+звука с Android и выдача клиентских потоков.
        int videoPort = 9000;
        File dataDir = new File("server-data");
        boolean noGui = false;
        boolean legacyPortArg = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (("--http-port".equals(arg) || "--control-port".equals(arg))
                    && i + 1 < args.length) {
                httpPort = Integer.parseInt(args[++i]);
            } else if ("--video-port".equals(arg) && i + 1 < args.length) {
                videoPort = Integer.parseInt(args[++i]);
            } else if (("--telemetry-port".equals(arg)
                    || "--stream-port".equals(arg)
                    || "--relay-port".equals(arg))
                    && i + 1 < args.length) {
                // Старые параметры оставлены для совместимости команд запуска,
                // но отдельных портов больше нет.
                i++;
                legacyPortArg = true;
            } else if ("--data-dir".equals(arg) && i + 1 < args.length) {
                dataDir = new File(args[++i]);
            } else if ("--no-gui".equals(arg)) {
                noGui = true;
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("Huawei360 Server  --http-port 8000 --video-port 9000 "
                        + "--data-dir server-data [--no-gui]");
                System.out.println("  --http-port / --control-port — порт управления "
                        + "(HTTP, API, файлы, телеметрия, Scrcpy relay)");
                System.out.println("  --video-port — порт видео/звука и клиентских потоков");
                System.out.println("  --telemetry-port, --stream-port, --relay-port устарели "
                        + "и игнорируются");
                return;
            }
        }
        if (legacyPortArg) {
            System.out.println("Предупреждение: --telemetry-port/--stream-port/--relay-port "
                    + "устарели и игнорируются. Телеметрия и Scrcpy relay работают на "
                    + "порту управления, клиентские потоки — на видео-порту.");
        }

        // Relay теперь внутренний: слушает loopback-порт 0, а внешний доступ
        // к нему идёт через порт управления (мультиплексор HTTP + relay).
        ServerConfig scrcpyConfig = new ServerConfig();
        scrcpyConfig.setBindAddress("127.0.0.1");
        scrcpyConfig.setPort(0);
        scrcpyConfig.setMinPasswordLength(0);
        RelayServer relay = new RelayServer(scrcpyConfig);
        try {
            relay.start();
        } catch (Exception e) {
            System.err.println("Не удалось запустить Scrcpy relay: " + e.getMessage());
            System.exit(1);
            return;
        }
        int relayInternalPort = relay.getLocalPort();
        if (relayInternalPort <= 0) {
            System.err.println("Не удалось определить внутренний порт Scrcpy relay.");
            relay.stop();
            System.exit(1);
            return;
        }

        CameraServer server = new CameraServer(dataDir, httpPort, videoPort, relayInternalPort);
        server.setRelayServer(relay);
        try {
            server.start();
        } catch (Exception e) {
            System.err.println("Не удалось запустить сервер: " + e.getMessage());
            relay.stop();
            System.exit(1);
            return;
        }

        AtomicBoolean stopping = new AtomicBoolean(false);
        Runnable shutdown = () -> {
            if (stopping.compareAndSet(false, true)) {
                relay.stop();
                server.stop();
            }
        };
        System.out.println("Huawei360 Server запущен. Порт управления "
                + "(HTTP/API/телеметрия/Scrcpy relay): " + httpPort
                + ", видео/звук: " + videoPort + ".");
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown));
        if (noGui) {
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        SwingUtilities.invokeLater(() -> {
            ServerFrame frame = new ServerFrame(server, () -> {
                shutdown.run();
                System.exit(0);
            });
            frame.setVisible(true);
        });
    }
}
