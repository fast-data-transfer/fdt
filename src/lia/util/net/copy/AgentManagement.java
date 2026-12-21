package lia.util.net.copy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import lia.util.net.common.Config;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.*;

final class AgentManagement {
    private static final String PREFIX = "/v1";
    private static volatile boolean enabled;
    private static volatile boolean ready;

    private AgentManagement() {}

    static boolean enabled() {
        return enabled;
    }

    static void ready() { ready = true; }

    static void start(Config config) throws Exception {
        SessionReports.enableConsole();
        config.getConfigMap().put("fdt.coordinator.v1", "1");
        String port = (String) config.getConfigMap().get("-managementPort");
        if (port == null) return;
        if (!config.isThirdPartyCopyAgent()) throw new IllegalArgumentException("HTTPS management requires -agent");
        if (config.getListenAddress() == null || config.getSourceAddressFilter() == null) {
            throw new IllegalArgumentException("Managed FDT listeners require -FDT_LISTEN and -f");
        }
        SessionReports.prune();
        Properties credentials = new Properties();
        try (InputStream input = Files.newInputStream(Paths.get(required(config, "-managementSecrets")))) {
            credentials.load(input);
        }
        String token = credentials.getProperty("token", "");
        if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("Invalid management token");
        char[] password = credentials.getProperty("keyStorePassword", "").toCharArray();
        SSLContext tls = SSLContext.getInstance("TLS");
        try (InputStream input = Files.newInputStream(Paths.get(required(config, "-managementKeyStore")))) {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(input, password);
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            tls.init(keys.getKeyManagers(), null, null);
        } finally {
            Arrays.fill(password, '\0');
        }
        // Local filesystem paths and credentials are not part of the FDT wire configuration.
        config.getConfigMap().remove("-managementSecrets");
        config.getConfigMap().remove("-managementKeyStore");
        String bind = (String) config.getConfigMap().getOrDefault("-managementBind", config.getListenAddress());
        HttpsServer server = HttpsServer.create(new InetSocketAddress(bind, Integer.parseInt(port)), 32);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        byte[] authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        server.createContext(PREFIX + "/", exchange -> handle(exchange, authorization));
        ExecutorService workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
        server.setExecutor(workers);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(0);
            workers.shutdownNow();
        }));
        config.getConfigMap().put("fdt.management.enabled", "1");
        enabled = true;
        server.start();
    }

    private static String required(Config config, String name) {
        String value = (String) config.getConfigMap().get(name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    private static void handle(HttpExchange exchange, byte[] authorization) throws IOException {
        try {
            String supplied = exchange.getRequestHeaders().getFirst("Authorization");
            if (supplied == null || !MessageDigest.isEqual(authorization, supplied.getBytes(StandardCharsets.UTF_8))) {
                reply(exchange, 401, "Authentication required".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String method = exchange.getRequestMethod();
            String[] path = exchange.getRequestURI().getPath().split("/");
            Properties result = new Properties();
            if (path.length == 3 && path[2].equals("health") && method.equals("GET")) {
                result.setProperty("protocol", "1");
                result.setProperty("state", ready ? "ONLINE" : "STARTING");
                result.setProperty("backups", "true");
            } else if (path.length == 3 && path[2].equals("backups") && method.equals("GET")) {
                result = DestinationBackups.list();
            } else if (path.length >= 4 && path[2].equals("sessions")) {
                UUID id = UUID.fromString(path[3]);
                FDTSession session = FDTSessionManager.getInstance().getSession(id);
                if (path.length == 4 && method.equals("GET")) {
                    result = session == null ? SessionReports.read(id) : SessionReports.live(session);
                    if (result.isEmpty()) {
                        reply(exchange, 404, new byte[0]);
                        return;
                    }
                } else if (path.length == 5 && path[4].equals("log") && method.equals("GET")) {
                    reply(exchange, 200, SessionReports.tail(id));
                    return;
                } else if (path.length == 5 && path[4].equals("cancel") && method.equals("POST")) {
                    if (session != null) session.close("Cancelled by coordinator", null);
                    result = session == null ? SessionReports.read(id) : SessionReports.live(session);
                    if (result.isEmpty()) {
                        reply(exchange, 404, new byte[0]);
                        return;
                    }
                } else {
                    reply(exchange, 404, new byte[0]);
                    return;
                }
            } else if (path.length >= 4 && path[2].equals("backups")) {
                UUID id = UUID.fromString(path[3]);
                if (path.length == 4 && method.equals("GET")) {
                    result = DestinationBackups.manifest(id);
                } else if (path.length == 5 && path[4].equals("restore") && method.equals("POST")) {
                    Properties input = new Properties();
                    byte[] body = readRequest(exchange.getRequestBody());
                    input.load(new ByteArrayInputStream(body));
                    result = DestinationBackups.restore(id, input);
                } else {
                    reply(exchange, 404, new byte[0]);
                    return;
                }
            } else {
                reply(exchange, 404, new byte[0]);
                return;
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            result.store(body, null);
            reply(exchange, 200, body.toByteArray());
        } catch (IllegalArgumentException | IOException failure) {
            reply(exchange, 400, String.valueOf(failure.getMessage()).getBytes(StandardCharsets.UTF_8));
        } finally {
            exchange.close();
        }
    }

    private static byte[] readRequest(InputStream stream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        int count;
        while ((count = stream.read(chunk)) != -1) {
            if (buffer.size() + count > 16384) throw new IOException("Management request too large");
            buffer.write(chunk, 0, count);
        }
        return buffer.toByteArray();
    }

    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length != 0) exchange.getResponseBody().write(body);
    }
}
