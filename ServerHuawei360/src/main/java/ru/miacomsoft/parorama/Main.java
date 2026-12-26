package ru.miacomsoft.parorama;

import javax.swing.SwingUtilities;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

import ru.miacomsoft.scrcpy.server.RelayServer;
import ru.miacomsoft.scrcpy.server.ServerConfig;

public final class Main {
    public static void main(String[] args) {
        int httpPort = 8000;
        int videoPort = 9000;
        int telemetryPort = 9001;
        int streamPort = 8002;
        int relayPort = 7000;
        File dataDir = new File("server-data");
        boolean noGui = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--http-port".equals(arg) && i + 1 < args.length) {
                httpPort = Integer.parseInt(args[++i]);
            } else if ("--video-port".equals(arg) && i + 1 < args.length) {
                videoPort = Integer.parseInt(args[++i]);
            } else if ("--telemetry-port".equals(arg) && i + 1 < args.length) {
                telemetryPort = Integer.parseInt(args[++i]);
            } else if ("--stream-port".equals(arg) && i + 1 < args.length) {
                streamPort = Integer.parseInt(args[++i]);
            } else if ("--relay-port".equals(arg) && i + 1 < args.length) {
                relayPort = Integer.parseInt(args[++i]);
            } else if ("--data-dir".equals(arg) && i + 1 < args.length) {
                dataDir = new File(args[++i]);
            } else if ("--no-gui".equals(arg)) {
                noGui = true;
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("Huawei360 Server  --http-port 8000 --video-port 9000 "
                        + "--telemetry-port 9001 --stream-port 8002 --relay-port 7000 "
                        + "--data-dir server-data "
                        + "[--no-gui]");
                return;
            }
        }
        CameraServer server = new CameraServer(dataDir, httpPort, videoPort, telemetryPort,
                streamPort);
        try {
            server.start();
        } catch (Exception e) {
            System.err.println("Не удалось запустить сервер: " + e.getMessage());
            System.exit(1);
            return;
        }
        ServerConfig scrcpyConfig = new ServerConfig();
        scrcpyConfig.setBindAddress("0.0.0.0");
        scrcpyConfig.setPort(relayPort);
        scrcpyConfig.setMinPasswordLength(0);
        RelayServer relay = new RelayServer(scrcpyConfig);
        try {
            relay.start();
        } catch (Exception e) {
            System.err.println("Не удалось запустить Scrcpy relay: " + e.getMessage());
            server.stop();
            System.exit(1);
            return;
        }
        server.setRelayServer(relay);
        AtomicBoolean stopping = new AtomicBoolean(false);
        Runnable shutdown = () -> {
            if (stopping.compareAndSet(false, true)) {
                relay.stop();
                server.stop();
            }
        };
        System.out.println("Huawei360 Server запущен. Камера Android подключается к этому адресу "
                + "по портам HTTP " + httpPort + ", видео " + videoPort
                + ", телеметрия " + telemetryPort + ", клиентский поток " + streamPort
                + ", Scrcpy relay " + relayPort + ".");
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown));
        if (noGui) {
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        final int relayPortForFrame = relayPort;
        SwingUtilities.invokeLater(() -> {
            ServerFrame frame = new ServerFrame(server, relayPortForFrame, () -> {
                shutdown.run();
                System.exit(0);
            });
            frame.setVisible(true);
        });
    }
}
