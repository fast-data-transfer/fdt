/*
 * $Id$
 */
package lia.util.net.copy.disk;

import lia.util.net.copy.FileSession;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * This class is used to "check" if a {@link FileSession} is already copied or not
 * For the moment, two "remote" <code>{@link java.io.File}-s</code> are considered
 * equal only if they have the {@link java.io.File length} and {@link java.io.File lastModified} are the same for both
 * of them
 *
 * @author ramiro
 */
public class ResumeManager {

    /**
     * Logger used by this class
     */
    private static final transient Logger logger = Logger.getLogger(ResumeManager.class.getName());

    private static final ResumeManager _thisInstance = new ResumeManager();

    public static final ResumeManager getInstance() {
        return _thisInstance;
    }

    public void createEmpty(FileSession session) throws IOException {
        if (session.isNull()) return;
        Path destination = session.getFile().toPath().toAbsolutePath();
        Files.createDirectories(destination.getParent());
        Path stage = Files.createTempFile(destination.getParent(), ".fdt-empty-", ".tmp");
        try {
            Files.setLastModifiedTime(stage, FileTime.fromMillis(session.lastModified()));
            Files.move(stage, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    public boolean isFinished(FileSession fileSession) {

        try {
            if (fileSession.getFile().exists())
                if (fileSession.sessionSize() == fileSession.getFile().length() && fileSession.lastModified() == fileSession.getFile().lastModified()) {
                    return true;
                }
        } catch (Throwable t) {
            logger.log(Level.WARNING,
                    " [ ResumeManager ] Got exception checking if fileSession [ " + fileSession.fileName() + " / " + fileSession.sessionID()
                            + " ] is finished ",
                    t);
        }

        return false;
    }

}
