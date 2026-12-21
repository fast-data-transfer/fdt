package lia.util.net.copy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NetTestLoopbackTest {
    @TempDir Path directory;

    @Test
    void blockingSingleStreamPublishesProgressAtBothEnds() throws Exception {
        benchmark(false, 1, false);
    }

    @Test
    void blockingMultipleStreamsPublishProgressAndCancel() throws Exception {
        benchmark(false, 4, false);
    }

    @Test
    void blockingMultipleStreamsCanSendFromTheListener() throws Exception {
        benchmark(false, 4, true);
    }

    @Test
    void nonblockingMultipleStreamsPublishesProgressAtBothEnds() throws Exception {
        benchmark(true, 3, false);
    }

    @Test
    void pullSendsFromTheListeningPeer() throws Exception {
        benchmark(true, 2, true);
    }

    @Test
    void linuxKernelReceiverReportsProgressAndCancels() throws Exception {
        kernelReceiverBenchmark(false);
    }

    @Test
    void memorySendfileWithDefaultReceiverBlocking() throws Exception {
        memorySendfileBenchmark("-bio");
    }

    @Test
    void memorySendfileWithDefaultReceiverNonblocking() throws Exception {
        memorySendfileBenchmark("-nbio");
    }

    private void memorySendfileBenchmark(String mode) throws Exception {
        memorySendfileBenchmark(mode, false);
    }

    @Test
    void hugePageMemorySenderReportsProgressAndCancels() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Linux")
                && Boolean.getBoolean("fdt.test.hugePages"), "Enable huge-page tests explicitly");
        memorySendfileBenchmark("-nbio", true);
        assertTrue(log(directory.resolve("client.txt")).contains("huge-page snapshot="),
                () -> log(directory.resolve("client.txt")));
    }

    private void memorySendfileBenchmark(String mode, boolean hugePages) throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Linux"));
        int port = port();
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        Process server = launch(serverLog, port, mode, "-FDT_LISTEN", "127.0.0.1");
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            client = launchWithJvm(clientLog, port, Arrays.asList("-Dfdt.nettestMemorySendfile=true",
                    "-Dfdt.nettestHugePages=" + hugePages),
                    mode, "-c", "127.0.0.1", "-nettest", "-P", "2", "-genb", "-limit", "8M");
            awaitTraffic(client, clientLog, serverLog);
            assertTrue(log(clientLog).contains("Memory sendfile nettest sender enabled"));
            assertFalse(log(serverLog).contains("Kernel-discard nettest receiver enabled"));
            stop(server);
            assertTrue(client.waitFor(15, TimeUnit.SECONDS), () -> log(clientLog) + log(serverLog));
        } finally {
            stop(client);
            stop(server);
        }
    }

    @Test
    void linuxNonblockingKernelReceiverReportsProgressAndCancels() throws Exception {
        kernelReceiverBenchmark(true);
    }

    @Test
    void memorySenderAndKernelReceiverReportProgressAndCancel() throws Exception {
        kernelReceiverBenchmark(true, true);
    }

    private void kernelReceiverBenchmark(boolean nonblocking) throws Exception {
        kernelReceiverBenchmark(nonblocking, false);
    }

    private void kernelReceiverBenchmark(boolean nonblocking, boolean memorySender) throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Linux")
                && Boolean.getBoolean("fdt.test.skipRxCopy"), "Enable Linux kernel receive tests explicitly");
        int port = port();
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        String mode = nonblocking ? "-nbio" : "-bio";
        Process server = launchWithJvm(serverLog, port, Arrays.asList(
                "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                "-Dfdt.nettestSkipRxCopy=true"), mode, "-FDT_LISTEN", "127.0.0.1");
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            client = launchWithJvm(clientLog, port, memorySender ? Arrays.asList(
                    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                    "-Dfdt.nettestMemorySendfile=true") : java.util.Collections.emptyList(),
                    mode, "-c", "127.0.0.1", "-nettest", "-P", "2", "-limit", "8M", "-genb");
            awaitTraffic(client, clientLog, serverLog);
            assertTrue(log(serverLog).contains("Kernel-discard nettest receiver enabled"));
            stop(server);
            assertTrue(client.waitFor(15, TimeUnit.SECONDS), () -> log(clientLog) + log(serverLog));
        } finally {
            stop(client);
            stop(server);
        }
    }

    @Test
    void unavailableNativeModeFailsBeforeTraffic() throws Exception {
        assumeTrue(!System.getProperty("os.name").startsWith("Linux"), "Exercises rejection on a non-Linux JVM");
        int port = port();
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        Process server = launch(serverLog, port, "-nbio", "-FDT_LISTEN", "127.0.0.1");
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            client = launch(clientLog, port, "-nbio", "-c", "127.0.0.1", "-nettest", "-transport", "uring");
            assertTrue(client.waitFor(15, TimeUnit.SECONDS), () -> log(clientLog) + log(serverLog));
            assertNotEquals(0, client.exitValue());
            assertTrue(log(clientLog).contains("requires Linux") || log(serverLog).contains("requires Linux"));
            assertFalse(hasIncreasingProgress(clientLog));
        } finally {
            stop(client);
            stop(server);
        }
    }

    @Test
    void benchmarkDoesNotNeedDiskOrSearchForPayloadPaths() throws Exception {
        int port = port();
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        Process server = launch(serverLog, port, "-FDT_LISTEN", "127.0.0.1", "-reportDelay", "1");
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            client = launch(clientLog, port, "-c", "127.0.0.1", "-nettest", "-P", "1", "-reportDelay", "1",
                    "-preFilters", "a.missing.filter", "-postFilters", "a.missing.filter",
                    directory.resolve("ignored-source").toString());
            awaitTraffic(client, clientLog, serverLog);
            assertFalse(log(clientLog).contains("Started DiskReaderTasks"));
            assertFalse(log(clientLog).contains("ClassNotFoundException"));
            assertFalse(log(clientLog).contains("No such file"));
            awaitMessage(client, clientLog, "Net Out: ");
            awaitMessage(server, serverLog, "Net In: ");
        } finally {
            stop(client);
            stop(server);
        }
    }

    private static void awaitMessage(Process process, Path output, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (process.isAlive() && System.nanoTime() < deadline) {
            if (log(output).contains(expected)) return;
            Thread.sleep(100);
        }
        fail(log(output));
    }

    @Test
    void bufferedFileCopyHasExactContent() throws Exception {
        fileCopy("-readDepth", "4");
    }

    @Test
    void limitedNonblockingFileCopyHasExactContent() throws Exception {
        fileCopySize(2 * 1024 * 1024 + 19, "-limit", "1M", "-nbio");
    }

    @Test
    void automaticListenerAcceptsDataFromTheBoundInterface() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Linux"), "Linux routes the loopback /8 without aliases");
        fileCopy("-dataBind", "127.0.0.2");
    }

    @Test
    void sendfilePreservesFrameBoundaries() throws Exception {
        fileCopy("-sendfile");
    }

    @Test
    void directIoPreservesAnUnalignedTail() throws Exception {
        assumeTrue(Boolean.getBoolean("fdt.test.direct"), "Enable on a Linux JDK 21 host with STATX_DIOALIGN");
        fileCopy("-diskIO", "direct", "-readDepth", "4");
    }

    private void fileCopy(String... mode) throws Exception {
        fileCopySize(128 * 1024 + 19, mode);
    }

    private void fileCopySize(int size, String... mode) throws Exception {
        int port = port();
        Path source = directory.resolve("source");
        Path destination = Files.createDirectory(directory.resolve("output"));
        Files.write(destination.resolve("source"), new byte[256 * 1024]);
        byte[] content = new byte[size];
        new java.util.Random(7).nextBytes(content);
        Files.write(source, content);
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        List<String> serverOptions = new ArrayList<>(Arrays.asList("-FDT_LISTEN", "127.0.0.1",
                "-wCount", "2", "-tcpReceiveBuffer", "256K", "-notmp"));
        if (Arrays.asList(mode).contains("direct")) serverOptions.addAll(Arrays.asList("-diskIO", "direct"));
        Process server = launch(serverLog, port, serverOptions.toArray(new String[0]));
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            List<String> options = new ArrayList<>(Arrays.asList("-c", "127.0.0.1", "-P", "3",
                    "-tcpSendBuffer", "256K", "-dataBind", "127.0.0.1", "-d", destination.toString(), source.toString()));
            options.addAll(Arrays.asList(mode));
            client = launch(clientLog, port, options.toArray(new String[0]));
            assertTrue(client.waitFor(25, TimeUnit.SECONDS), () -> log(clientLog) + log(serverLog));
            assertEquals(0, client.exitValue(), () -> log(clientLog) + log(serverLog));
            assertArrayEquals(content, Files.readAllBytes(destination.resolve("source")));
        } finally {
            stop(client);
            stop(server);
        }
    }

    @Test
    void automaticDataPortsSupportMoreThanThreeConcurrentSessions() throws Exception {
        int control = port();
        Path serverLog = directory.resolve("server.txt");
        Process server = launch(serverLog, control, "-bio", "-FDT_LISTEN", "127.0.0.1");
        List<Process> clients = new ArrayList<>();
        try {
            waitForListener(control, server, serverLog);
            for (int i = 0; i < 5; i++) {
                Path output = directory.resolve("client-" + i + ".txt");
                Process client = launch(output, control, "-bio", "-c", "127.0.0.1", "-nettest", "-P", "1", "-limit", "1M");
                clients.add(client);
                awaitTraffic(client, output, serverLog);
            }
            java.util.Set<String> ports = new java.util.HashSet<>();
            java.util.regex.Matcher matches = java.util.regex.Pattern.compile("start listening on port: (\\d+)").matcher(log(serverLog));
            while (matches.find()) ports.add(matches.group(1));
            assertEquals(6, ports.size(), "Control listener and five distinct data listeners");
            assertTrue(clients.stream().allMatch(Process::isAlive));
        } finally {
            for (Process client : clients) stop(client);
            stop(server);
        }
    }

    @Test
    void dataCookieCannotAttachThroughTheDiscoveryListener() throws Exception {
        int control = port();
        Path serverLog = directory.resolve("server.txt"), clientLog = directory.resolve("client.txt");
        Process server = launch(serverLog, control, "-bio", "-FDT_LISTEN", "127.0.0.1");
        Process client = null;
        try {
            waitForListener(control, server, serverLog);
            client = launch(clientLog, control, "-bio", "-c", "127.0.0.1", "-nettest", "-P", "1", "-limit", "1M");
            awaitTraffic(client, clientLog, serverLog);
            String id = null;
            for (String line : Files.readAllLines(clientLog)) {
                if (!line.startsWith("FDT-COORDINATOR/1 ")) continue;
                Properties sample = new Properties();
                sample.load(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(line.substring("FDT-COORDINATOR/1 ".length()))));
                id = sample.getProperty("id");
                if (id != null) break;
            }
            assertNotNull(id);
            java.util.UUID uuid = java.util.UUID.fromString(id);
            try (java.net.Socket wrongListener = new java.net.Socket("127.0.0.1", control)) {
                wrongListener.setSoTimeout(1500);
                byte[] cookie = java.nio.ByteBuffer.allocate(17).put((byte) 1)
                        .putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
                wrongListener.getOutputStream().write(cookie);
                assertEquals(-1, wrongListener.getInputStream().read(), "Cookie must belong to this listener");
            }
            assertTrue(client.isAlive());
        } finally { stop(client); stop(server); }
    }

    @Test
    void explicitDataPortIsUsedAndReleasedForReuse() throws Exception {
        int control = port(), data = port();
        while (data == control) data = port();
        Path serverLog = directory.resolve("server.txt");
        Process server = launch(serverLog, control, "-bio", "-FDT_LISTEN", "127.0.0.1", "-tp", Integer.toString(data));
        Process first = null, rejected = null, next = null;
        try {
            waitForListener(control, server, serverLog);
            Path firstLog = directory.resolve("first.txt");
            first = launch(firstLog, control, "-bio", "-c", "127.0.0.1", "-nettest", "-P", "1", "-limit", "1M");
            awaitTraffic(first, firstLog, serverLog);
            assertTrue(log(serverLog).contains("start listening on port: " + data));
            Path rejectedLog = directory.resolve("rejected.txt");
            rejected = launch(rejectedLog, control, "-c", "127.0.0.1", "-nettest", "-P", "1");
            assertTrue(rejected.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, rejected.exitValue());
            assertTrue(log(rejectedLog).contains("No available FDT transfer port"));
            stop(first);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean released = false;
            while (System.nanoTime() < deadline) {
                try (java.net.Socket probe = new java.net.Socket("127.0.0.1", data)) {
                    Thread.sleep(50);
                } catch (java.net.ConnectException closed) { released = true; break; }
            }
            assertTrue(released, "Completed sessions must release their data listener");
            Path nextLog = directory.resolve("next.txt");
            next = launch(nextLog, control, "-bio", "-c", "127.0.0.1", "-nettest", "-P", "1", "-limit", "1M");
            awaitTraffic(next, nextLog, serverLog);
        } finally {
            stop(first); stop(rejected); stop(next); stop(server);
        }
    }

    private void benchmark(boolean nonblocking, int streams, boolean pull) throws Exception {
        int port = port();
        Path serverLog = directory.resolve("server.txt");
        Path clientLog = directory.resolve("client.txt");
        String mode = nonblocking ? "-nbio" : "-bio";
        Process server = launch(serverLog, port, mode, "-FDT_LISTEN", "127.0.0.1", "-S");
        Process client = null;
        try {
            waitForListener(port, server, serverLog);
            List<String> options = new ArrayList<>(Arrays.asList(mode, "-c", "127.0.0.1", "-nettest",
                    "-P", Integer.toString(streams), "-genb", "-limit", "8M",
                    "-fl", directory.resolve("missing-file-list").toString(), "-d",
                    directory.resolve("unused-output").toString()));
            if (pull) options.add("-pull");
            client = launch(clientLog, port, options.toArray(new String[0]));
            awaitTraffic(client, clientLog, serverLog);
            if (!nonblocking && streams > 1 && System.getProperty("os.name").startsWith("Mac")) {
                assertTrue(log(pull ? serverLog : clientLog).contains(
                        "Taking turns for blocking Mac loopback nettest writes across " + streams + " TCP streams"));
            }
            assertFalse(Files.exists(directory.resolve("unused-output")));
            stop(server);
            assertTrue(client.waitFor(15, TimeUnit.SECONDS), () -> log(clientLog) + log(serverLog));
        } finally {
            stop(client);
            stop(server);
        }
    }

    private static void awaitTraffic(Process client, Path clientLog, Path serverLog) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (client.isAlive() && System.nanoTime() < deadline) {
            if (hasIncreasingProgress(clientLog) && hasIncreasingProgress(serverLog)) return;
            Thread.sleep(100);
        }
        fail(log(clientLog) + log(serverLog));
    }

    private static boolean hasIncreasingProgress(Path log) throws IOException {
        long previous = 0;
        for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
            String prefix = "FDT-COORDINATOR/1 ";
            if (!line.startsWith(prefix)) continue;
            Properties sample = new Properties();
            try {
                sample.load(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(line.substring(prefix.length()))));
            } catch (IllegalArgumentException incompleteLine) {
                continue;
            }
            long bytes = Long.parseLong(sample.getProperty("networkBytes", "0"));
            if (previous > 0 && bytes > previous) return true;
            previous = bytes;
        }
        return false;
    }

    private static int port() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (java.net.SocketException failure) {
            assumeTrue(false, "Loopback bind failed: " + failure);
            throw failure;
        }
    }

    private Process launch(Path log, int port, String... options) throws IOException {
        return launchWithJvm(log, port, java.util.Collections.emptyList(), options);
    }

    private Process launchWithJvm(Path log, int port, List<String> jvmOptions, String... options) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        List<String> command = new ArrayList<>();
        command.add(java);
        command.addAll(jvmOptions);
        command.addAll(Arrays.asList("-cp", cp,
                "lia.util.net.copy.FDTMain", "-noupdates", "-coordinatorOutput",
                "-sessionDirectory", directory.resolve(log.getFileName() + ".sessions").toString(),
                "-p", Integer.toString(port), "-bs", "64K", "-sn", "2"));
        command.addAll(Arrays.asList(options));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static void waitForListener(int port, Process server, Path serverLog) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (server.isAlive() && System.nanoTime() < deadline) {
            try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
                return;
            } catch (java.net.ConnectException waiting) {
                Thread.sleep(50);
            }
        }
        fail(log(serverLog));
    }

    private static void stop(Process process) throws InterruptedException {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(3, TimeUnit.SECONDS);
            }
        }
    }

    private static String log(Path path) {
        try {
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            return failure.toString();
        }
    }
}
