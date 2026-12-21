package lia.util.net.copy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

final class DestinationBackups {
    private static final Map<UUID, List<FileChannel>> WRITERS = new HashMap<>();
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private DestinationBackups() {}

    private static Path directory() {
        return SessionReports.directory().resolve("backups").toAbsolutePath().normalize();
    }

    static void prepare(FDTSession session, Path root, Collection<FileSession> files, boolean backup) throws IOException {
        Path base = canonicalRoot(root);
        Path originalRoot = root.toAbsolutePath().normalize();
        Set<Path> outputs = new LinkedHashSet<>();
        List<Path> replaced = new ArrayList<>();
        for (FileSession file : files) {
            Path relative = originalRoot.relativize(file.getFile().toPath().toAbsolutePath().normalize());
            Path output = checked(base, base.resolve(relative));
            if (!outputs.add(output)) throw new IOException("Duplicate destination " + output);
        }
        reserve(session.sessionID(), outputs);
        try {
            if (backup) {
                for (FileSession file : files) {
                    Path relative = originalRoot.relativize(file.getFile().toPath().toAbsolutePath().normalize());
                    Path output = checked(base, base.resolve(relative));
                    if (Files.exists(output, NOFOLLOW) && (file.sessionSize() != Files.size(output)
                            || file.lastModified() != Files.getLastModifiedTime(output).toMillis())) replaced.add(output);
                }
                if (base.startsWith(directory()) || directory().startsWith(base)) {
                    throw new IOException("The destination must be separate from the backup directory");
                }
                publish(session.sessionID(), base, replaced);
                SessionReports.append(session.sessionID(), "Backed up " + replaced.size() + " destination files");
            }
        } catch (IOException | RuntimeException failure) {
            release(session.sessionID());
            throw failure;
        }
    }

    private static synchronized void reserve(UUID owner, Collection<Path> paths) throws IOException {
        String user = System.getProperty("user.name").replaceAll("[^A-Za-z0-9_.-]", "_");
        Path lockDirectory = canonicalRoot(Paths.get(System.getProperty("java.io.tmpdir"), "fdt-destination-locks-" + user));
        if (!Files.exists(lockDirectory, NOFOLLOW)) {
            try {
                if (lockDirectory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Files.createDirectory(lockDirectory, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
                } else {
                    Files.createDirectory(lockDirectory);
                }
            } catch (FileAlreadyExistsException ignored) {
                // Another FDT process initialized the lock directory.
            }
        }
        if (!Files.isDirectory(lockDirectory, NOFOLLOW)) throw new IOException("Unsafe destination lock directory");
        List<FileChannel> acquired = new ArrayList<>();
        try {
            for (Path path : paths) {
                Path lock = lockDirectory.resolve(lockName(path));
                FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW);
                acquired.add(channel);
                FileLock held = channel.tryLock();
                if (held == null) throw new IOException("Conflicting destination write: " + path);
            }
            WRITERS.put(owner, acquired);
        } catch (OverlappingFileLockException failure) {
            closeLocks(acquired);
            throw new IOException("Conflicting destination write", failure);
        } catch (IOException | RuntimeException failure) {
            closeLocks(acquired);
            throw failure;
        }
    }

    private static String lockName(Path path) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(path.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void closeLocks(List<FileChannel> channels) {
        for (FileChannel channel : channels) {
            try {
                channel.close();
            } catch (IOException failure) {
                java.util.logging.Logger.getLogger(DestinationBackups.class.getName())
                        .log(java.util.logging.Level.WARNING, "Cannot release destination lock", failure);
            }
        }
    }

    static synchronized void release(UUID owner) {
        List<FileChannel> channels = WRITERS.remove(owner);
        if (channels != null) closeLocks(channels);
    }

    private static Path canonicalRoot(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        // macOS exposes /tmp and /var through trusted system aliases.
        Path temporary = Paths.get("/tmp");
        Path variable = Paths.get("/var");
        for (Path alias : Arrays.asList(temporary, variable)) {
            if (absolute.startsWith(alias) && Files.isSymbolicLink(alias)) {
                return alias.toRealPath().resolve(alias.relativize(absolute));
            }
        }
        return absolute;
    }

    private static Path checked(Path base, Path candidate) throws IOException {
        Path target = candidate.normalize();
        if (target.equals(base) || !target.startsWith(base) || target.startsWith(directory())) {
            throw new IOException("Path escapes the destination: " + candidate);
        }
        for (Path parent = target; parent != null; parent = parent.getParent()) {
            // Resolve the system's canonical temporary root before passing it to this method.
            if (Files.isSymbolicLink(parent)) throw new IOException("Symbolic link in destination: " + parent);
            if (Files.exists(parent, NOFOLLOW)
                    && !(parent.equals(target) ? Files.isRegularFile(parent, NOFOLLOW) : Files.isDirectory(parent, NOFOLLOW))) {
                throw new IOException("Unsupported destination entry: " + parent);
            }
        }
        return target;
    }

    private static void publish(UUID id, Path base, List<Path> existing) throws IOException {
        Files.createDirectories(directory());
        Path stage = Files.createTempDirectory(directory(), ".backup-");
        try {
            Properties manifest = new Properties();
            manifest.setProperty("id", id.toString());
            manifest.setProperty("root", base.toString());
            manifest.setProperty("created", java.time.Instant.now().toString());
            manifest.setProperty("count", Integer.toString(existing.size()));
            for (int index = 0; index < existing.size(); index++) {
                Path file = checked(base, existing.get(index));
                BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW);
                Files.copy(file, stage.resolve("file-" + index), NOFOLLOW, StandardCopyOption.COPY_ATTRIBUTES);
                BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW);
                if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                        || !Objects.equals(before.fileKey(), after.fileKey())) {
                    throw new IOException("Destination changed during backup: " + file);
                }
                manifest.setProperty("path." + index, base.relativize(file).toString());
            }
            SessionReports.store(stage.resolve("manifest.properties"), manifest);
            Files.move(stage, directory().resolve(id.toString()), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (Files.isDirectory(stage)) {
                try (DirectoryStream<Path> children = Files.newDirectoryStream(stage)) {
                    for (Path entry : children) Files.deleteIfExists(entry);
                }
                Files.deleteIfExists(stage);
            }
        }
    }

    static void command(String action) throws IOException {
        String[] parts = action.split("/");
        Properties result;
        if (parts.length == 1 && parts[0].equals("backups")) {
            result = list();
        } else if (parts.length == 2 && parts[0].equals("backups")) {
            result = manifest(UUID.fromString(parts[1]));
        } else if (parts.length == 3 && parts[0].equals("backups") && parts[2].equals("restore")) {
            Properties input = new Properties();
            input.load(System.in);
            result = restore(UUID.fromString(parts[1]), input);
        } else {
            throw new IOException("Unknown backup operation");
        }
        result.store(System.out, null);
    }

    static Properties list() throws IOException {
        Properties result = new Properties();
        if (!Files.isDirectory(directory())) return result;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory())) {
            for (Path entry : entries) {
                try {
                    UUID id = UUID.fromString(entry.getFileName().toString());
                    Properties manifest = manifest(id);
                    result.setProperty(id.toString(), manifest.getProperty("created") + " | "
                            + manifest.getProperty("count") + " files | " + manifest.getProperty("root"));
                } catch (IllegalArgumentException | NoSuchFileException ignored) {
                    // Staging directory or incomplete backup.
                }
            }
        }
        return result;
    }

    static Properties manifest(UUID id) throws IOException {
        Properties result = new Properties();
        try (InputStream input = Files.newInputStream(directory().resolve(id.toString()).resolve("manifest.properties"))) {
            result.load(input);
        }
        return result;
    }

    static Properties restore(UUID id, Properties request) throws IOException {
        Properties manifest = manifest(id);
        boolean inPlace = Boolean.parseBoolean(request.getProperty("inPlace"));
        Path root = Paths.get(manifest.getProperty("root"));
        Path base = inPlace ? root : canonicalRoot(Paths.get(request.getProperty("folder", "")));
        if (inPlace && !id.toString().equals(request.getProperty("confirm"))) {
            throw new IOException("In-place restore needs confirmation of the backup ID");
        }
        if (!inPlace && (request.getProperty("folder", "").trim().isEmpty() || Files.exists(base, NOFOLLOW))) {
            throw new IOException("Choose a new destination folder");
        }
        int count = Integer.parseInt(manifest.getProperty("count"));
        Map<Integer, Path> targets = new LinkedHashMap<>();
        List<Path> previous = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            Path target = checked(base, base.resolve(manifest.getProperty("path." + index)));
            targets.put(index, target);
            if (Files.exists(target, NOFOLLOW)) previous.add(target);
        }
        UUID operation = UUID.randomUUID();
        reserve(operation, targets.values());
        try {
            Properties result = new Properties();
            if (inPlace && !previous.isEmpty()) {
                publish(operation, base, previous);
                result.setProperty("previousBackup", operation.toString());
            }
            for (Map.Entry<Integer, Path> entry : targets.entrySet()) {
                Path target = entry.getValue();
                try {
                    checked(base, target);
                    Files.createDirectories(target.getParent());
                    Path stage = Files.createTempFile(target.getParent(), ".restore-", ".tmp");
                    try {
                        Files.copy(directory().resolve(id.toString()).resolve("file-" + entry.getKey()),
                                stage, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                        if (inPlace) {
                            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            Files.createLink(target, stage);
                        }
                    } finally {
                        Files.deleteIfExists(stage);
                    }
                    result.setProperty(target.toString(), "Restored");
                } catch (IOException failure) {
                    result.setProperty(target.toString(), "Failed: " + failure.getMessage());
                }
            }
            return result;
        } finally {
            release(operation);
        }
    }
}
