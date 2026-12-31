package dev.commonpooldoctor.validation;

import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Executors;

/** Backends locais: HTTP lento (kind=http) e socket lento (kind=socket). */
public final class LocalBackends {
    public static final int HTTP_PORT;
    public static final int SOCKET_PORT;

    private LocalBackends() {
    }

    static {
        int httpPort;
        int socketPort;
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/slow", exchange -> {
                int ms = 100;
                try {
                    String q = exchange.getRequestURI().getQuery();
                    if (q != null && q.startsWith("ms=")) {
                        ms = Integer.parseInt(q.substring(3));
                    }
                } catch (Exception ignored) {
                }
                try {
                    Thread.sleep(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = "ok".getBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            httpPort = server.getAddress().getPort();
        } catch (Throwable t) {
            httpPort = -1;
        }
        try {
            ServerSocket ss = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
            socketPort = ss.getLocalPort();
            Thread acceptor = new Thread(() -> {
                while (true) {
                    try {
                        Socket s = ss.accept();
                        Thread h = new Thread(() -> handleSocket(s), "harness-socket-worker");
                        h.setDaemon(true);
                        h.start();
                    } catch (Throwable t) {
                        return;
                    }
                }
            }, "harness-socket-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        } catch (Throwable t) {
            socketPort = -1;
        }
        HTTP_PORT = httpPort;
        SOCKET_PORT = socketPort;
    }

    private static void handleSocket(Socket s) {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line = r.readLine();
            int ms = 100;
            try {
                if (line != null) {
                    ms = Integer.parseInt(line.trim());
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(ms);
            PrintWriter w = new PrintWriter(s.getOutputStream(), true);
            w.println("ok");
            w.flush();
        } catch (Throwable ignored) {
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
