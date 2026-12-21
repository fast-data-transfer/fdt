package lia.util.net.copy;

import lia.util.net.common.Config;
import lia.util.net.common.Utils;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

final class SessionReports {
    private static final Logger LOG = Logger.getLogger(SessionReports.class.getName());
    private static final String PREFIX = "FDT-COORDINATOR/1 ";
    private static final long RETENTION_MILLIS = TimeUnit.DAYS.toMillis(14);

    private SessionReports() {}

    static Path directory() {
        return Config.getInstance().getSessionDirectory().toPath();
    }

    static void prune() throws IOException {
        Files.createDirectories(directory());
        long cutoff = System.currentTimeMillis() - RETENTION_MILLIS;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory())) {
            for (Path entry : entries) {
                if (entry.getFileName().toString().matches("[0-9a-f-]{36}\\.(status|log)")
                        && Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    private static Path stateFile(UUID id) {
        return directory().resolve(id + ".status");
    }

    static boolean claim(UUID id) throws IOException {
        Files.createDirectories(directory());
        Properties state = new Properties();
        state.setProperty("id", id.toString());
        state.setProperty("role", "SOURCE");
        state.setProperty("state", "STARTING");
        state.setProperty("started", Long.toString(System.currentTimeMillis()));
        try (OutputStream stream = Files.newOutputStream(stateFile(id), StandardOpenOption.CREATE_NEW)) {
            state.store(stream, null);
            return true;
        } catch (FileAlreadyExistsException duplicate) {
            return false;
        }
    }

    static Properties read(UUID id) {
        Properties state = new Properties();
        try (InputStream stream = Files.newInputStream(stateFile(id))) {
            state.load(stream);
            if ("STARTING".equals(state.getProperty("state"))) {
                state.setProperty("state", "UNKNOWN");
            }
        } catch (IOException ignored) {
            // Missing or unavailable session.
        }
        return state;
    }

    static Properties snapshot(FDTSession session, String state, String error, boolean finished) {
        Properties result = new Properties();
        result.setProperty("id", session.sessionID().toString());
        result.setProperty("role", session instanceof FDTReaderSession ? "SOURCE" : "DESTINATION");
        result.setProperty("state", state);
        long networkBytes = session.getTransportProvider() == null ? 0 : session.getTransportProvider().getUtilBytes();
        result.setProperty("bytes", Long.toString(session.isNetTest() ? networkBytes : session.getTotalBytes()));
        result.setProperty("total", Long.toString(session.isNetTest() || session.getSize() <= 0 ? -1 : session.getSize()));
        result.setProperty("networkBytes", Long.toString(networkBytes));
        result.setProperty("started", Long.toString(session.startTimeMillis));
        result.setProperty("sampled", Long.toString(System.currentTimeMillis()));
        if (finished) result.setProperty("ended", result.getProperty("sampled"));
        if (error != null) result.setProperty("error", error);
        return result;
    }

    static Properties live(FDTSession session) {
        return snapshot(session, session.isClosed() ? "FINISHING" : "RUNNING", null, false);
    }

    static void started(FDTSession session) {
        if (session.isCommandOnly()) return;
        append(session.sessionID(), "Session opened");
    }

    static void failed(UUID id, Exception failure) {
        Properties state = read(id);
        state.setProperty("state", "FAILED");
        state.setProperty("error", failure.toString());
        state.setProperty("ended", Long.toString(System.currentTimeMillis()));
        append(id, "Dispatch failed: " + failure);
        write(id, state);
    }

    static void finished(FDTSession session, String message, Throwable failure) {
        String error = failure == null ? message : (message == null ? "" : message + ": ") + failure;
        String state = error == null ? "SUCCEEDED" : "Cancelled by coordinator".equals(message) ? "CANCELLED" : "FAILED";
        Properties sample = snapshot(session, state, error, true);
        append(session.sessionID(), state + " " + sample.getProperty("bytes") + " bytes"
                + (error == null ? "" : " " + error));
        write(session.sessionID(), sample);
        emit(sample);
    }

    static void enableConsole() {
        if (!Config.getInstance().getConfigMap().containsKey("-coordinatorOutput")) return;
        Utils.getMonitoringExecService().scheduleWithFixedDelay(() -> {
            for (FDTSession session : FDTSessionManager.getInstance().sessions()) {
                if (!session.isCommandOnly()) emit(live(session));
            }
        }, 0, 250, TimeUnit.MILLISECONDS);
    }

    private static void emit(Properties sample) {
        if (!Config.getInstance().getConfigMap().containsKey("-coordinatorOutput")) return;
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            sample.store(payload, null);
            System.out.println(PREFIX + Base64.getEncoder().encodeToString(payload.toByteArray()));
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
    }

    static void append(UUID id, String message) {
        try {
            Files.createDirectories(directory());
            Files.write(directory().resolve(id + ".log"),
                    (java.time.Instant.now() + " " + message + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            LOG.log(Level.WARNING, "Unable to append session log for " + id, failure);
        }
    }

    static byte[] tail(UUID id) throws IOException {
        Path file = directory().resolve(id + ".log");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new byte[0];
        try (RandomAccessFile log = new RandomAccessFile(file.toFile(), "r")) {
            byte[] result = new byte[(int) Math.min(log.length(), 65536)];
            log.seek(log.length() - result.length);
            log.readFully(result);
            return result;
        }
    }

    static void store(Path path, Properties data) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".fdt-", ".tmp");
        try {
            try (OutputStream stream = Files.newOutputStream(temporary)) {
                data.store(stream, null);
            }
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void write(UUID id, Properties state) {
        try {
            Files.createDirectories(directory());
            store(stateFile(id), state);
        } catch (IOException failure) {
            LOG.log(Level.WARNING, "Unable to save session result for " + id, failure);
        }
    }
}
