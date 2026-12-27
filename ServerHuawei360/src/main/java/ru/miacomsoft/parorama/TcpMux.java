package ru.miacomsoft.parorama;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Мультиплексор одного внешнего TCP-порта: смотрит начало первого пакета
 * (строку) и проксирует соединение на один из внутренних loopback-портов.
 *
 * <p>Используется, чтобы сервер слушал только два внешних порта:
 * порт управления (HTTP + Scrcpy relay) и видео-порт (видео камеры +
 * клиентские потоки). Внутренние обработчики остаются обычными TCP/HTTP
 * серверами на 127.0.0.1.</p>
 */
final class TcpMux implements AutoCloseable {
    interface Router {
        /** @return внутренний порт назначения или -1, если соединение не распознано */
        int targetFor(String firstLine);
    }

    private final String name;
    private final int publicPort;
    private final Router router;
    private final ExecutorService executor;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket serverSocket;
    private volatile boolean running;

    TcpMux(String name, int publicPort, Router router, ExecutorService executor) {
        this.name = name;
        this.publicPort = publicPort;
        this.router = router;
        this.executor = executor;
    }

    void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(publicPort), 128);
        this.serverSocket = ss;
        this.running = true;
        executor.execute(this::acceptLoop);
    }

    int getPublicPort() {
        return publicPort;
    }

    private void acceptLoop() {
        while (running) {
            try {
                ServerSocket ss = serverSocket;
                if (ss == null) {
                    return;
                }
                Socket socket = ss.accept();
                if (!running) {
                    closeQuietly(socket);
                    return;
                }
                clients.add(socket);
                executor.execute(() -> handle(socket));
            } catch (IOException | RuntimeException e) {
                if (running) {
                    System.err.println("[" + name + "] accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(15000);
            InputStream clientInput = new BufferedInputStream(client.getInputStream(), 64 * 1024);
            ByteArrayOutputStream prefix = new ByteArrayOutputStream(512);
            String firstLine = readFirstLine(clientInput, prefix, 16 * 1024);
            if (firstLine == null && prefix.size() == 0) {
                closeQuietly(client);
                clients.remove(client);
                return;
            }

            int targetPort = router.targetFor(firstLine == null ? "" : firstLine);
            if (targetPort <= 0) {
                closeQuietly(client);
                clients.remove(client);
                return;
            }

            upstream = new Socket();
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress("127.0.0.1", targetPort), 5000);
            OutputStream upOut = upstream.getOutputStream();
            prefix.writeTo(upOut);
            upOut.flush();
            client.setSoTimeout(0);

            final Socket w = upstream;
            final Socket c = client;
            final InputStream upIn = new BufferedInputStream(w.getInputStream(), 64 * 1024);
            final OutputStream clientOut = c.getOutputStream();
            final AtomicInteger remaining = new AtomicInteger(2);
            executor.execute(() -> pipe(name + "-up", c, w, clientInput, upOut, w, remaining));
            executor.execute(() -> pipe(name + "-down", c, w, upIn, clientOut, c, remaining));
        } catch (Exception e) {
            closeQuietly(upstream);
            closeQuietly(client);
            clients.remove(client);
            if (running && !isBenign(e)) {
                System.err.println("[" + name + "] connection error: " + e.getMessage());
            }
        }
    }

    /**
     * Читает первую строку (до {@code \n}) и одновременно сохраняет полученные
     * байты в prefix, чтобы затем переслать их внутреннему обработчику.
     * Строка нужна только для выбора обработчика; бинарные данные после неё
     * остаются в BufferedInputStream.
     */
    private static String readFirstLine(InputStream input, ByteArrayOutputStream prefix,
                                        int maxBytes) throws IOException {
        StringBuilder line = new StringBuilder();
        while (prefix.size() < maxBytes) {
            int b = input.read();
            if (b < 0) {
                return line.length() == 0 ? null : line.toString();
            }
            prefix.write(b);
            if (b == '\n') {
                String value = line.toString();
                if (!value.trim().isEmpty()) {
                    return value;
                }
                // Пропускаем пустые строки перед запросом/JSON.
                line.setLength(0);
                continue;
            }
            if (b != '\r') {
                line.append((char) (b & 0xFF));
            }
        }
        return line.toString();
    }

    private void pipe(String label, Socket client, Socket upstream,
                      InputStream input, OutputStream output, Socket destination,
                      AtomicInteger remaining) {
        byte[] buffer = new byte[64 * 1024];
        try {
            int n;
            while ((n = input.read(buffer)) >= 0) {
                if (n == 0) {
                    continue;
                }
                output.write(buffer, 0, n);
                output.flush();
            }
            try {
                destination.shutdownOutput();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            closeQuietly(client);
            closeQuietly(upstream);
            if (running && !isBenign(e)) {
                System.err.println("[" + label + "] " + e.getMessage());
            }
        } finally {
            if (remaining.decrementAndGet() == 0) {
                closeQuietly(client);
                closeQuietly(upstream);
                clients.remove(client);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        closeQuietly(serverSocket);
        for (Socket socket : clients) {
            closeQuietly(socket);
        }
        clients.clear();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static boolean isBenign(Throwable e) {
        String message = e == null ? null : e.getMessage();
        if (message == null) {
            return true;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("socket closed")
                || lower.contains("connection reset")
                || lower.contains("broken pipe")
                || lower.contains("connection closed");
    }
}
