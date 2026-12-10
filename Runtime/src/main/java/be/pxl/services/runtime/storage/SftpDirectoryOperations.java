package be.pxl.services.runtime.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.sshd.sftp.client.SftpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.integration.file.remote.session.Session;

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.buildCollisionFreeName;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.INCOMING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isAlreadyExistsError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isDirectory;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isSafeSegment;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.shortToken;

/**
 * Shared low-level SFTP directory, atomic rename, listing, and cleanup primitives
 * with a bounded TTL directory-existence cache to eliminate redundant round-trips.
 */
final class SftpDirectoryOperations {

    private static final Logger LOGGER = LoggerFactory.getLogger(SftpDirectoryOperations.class);
    private static final Duration MISSING_ROOT_WARN_INTERVAL = Duration.ofSeconds(60);
    private static final Duration VERIFIED_DIR_TTL = Duration.ofMinutes(5);
    private static final int MAX_VERIFIED_DIRECTORIES = 1_024;
    private static final int RENAME_LOCK_STRIPES = 64;

    private final String rootDir;
    private final Clock clock;
    private final AtomicReference<Instant> lastMissingRootWarnAt = new AtomicReference<>();
    private final ConcurrentHashMap<String, Instant> verifiedDirectories = new ConcurrentHashMap<>();
    private final ReentrantLock[] renameLockStripes = createRenameLockStripes();

    SftpDirectoryOperations(String rootDir, Clock clock) {
        this.rootDir = rootDir;
        this.clock = clock;
    }

    /**
     * Customer folders of one stage, e.g. the subfolders of {@code <root>/incoming}. Empty when the stage
     * folder does not exist yet; only a missing {@code incoming/} is warned about, because the other
     * stage folders are created on first use.
     */
    Optional<List<String>> listStageCustomers(Session<SftpClient.DirEntry> session, String stage) throws IOException {
        String stageRoot = joinPath(rootDir, stage);
        try {
            return Optional.of(listSafeSubdirectories(session, stageRoot));
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                if (INCOMING_DIR.equals(stage)) {
                    warnMissingIncomingRootThrottled(stageRoot);
                }
                return Optional.empty();
            }
            throw ex;
        }
    }

    SftpClient.DirEntry[] listDirectoryEntries(Session<SftpClient.DirEntry> session, String dirPath)
            throws IOException {
        try {
            SftpClient.DirEntry[] entries = session.list(dirPath);
            return entries != null ? entries : new SftpClient.DirEntry[0];
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                return new SftpClient.DirEntry[0];
            }
            throw ex;
        }
    }

    List<String> listSafeSubdirectories(Session<SftpClient.DirEntry> session, String parentDir) throws IOException {
        SftpClient.DirEntry[] entries = session.list(parentDir);
        if (entries == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (SftpClient.DirEntry entry : entries) {
            String name = entry.getFilename();
            if (isDirectory(entry) && isSafeSegment(name)) {
                names.add(name);
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    Optional<String> renameIntoEnsuredDirectory(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String parentDir,
            String targetDir,
            String filename
    ) throws IOException {
        boolean usedParentCache = parentDir != null && ensureDirectoryExists(session, parentDir);
        boolean usedCache = ensureDirectoryExists(session, targetDir);
        Optional<String> destination = renameWithoutOverwrite(session, sourcePath, targetDir, filename);
        if (destination.isEmpty() && (usedCache || usedParentCache)) {
            if (parentDir != null) {
                verifiedDirectories.remove(parentDir);
                ensureDirectoryExists(session, parentDir);
            }
            verifiedDirectories.remove(targetDir);
            ensureDirectoryExists(session, targetDir);
            destination = renameWithoutOverwrite(session, sourcePath, targetDir, filename);
        }
        return destination;
    }

    /**
     * Renames {@code sourcePath} into {@code targetDir} without ever overwriting an existing file.
     * Uses direct {@link SftpClient#rename(String, String)} (no {@code CopyMode.Overwrite}) when
     * backed by a real SFTP session, falling back to a collision-free name if the target exists.
     */
    Optional<String> renameWithoutOverwrite(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String targetDir,
            String filename
    ) throws IOException {
        String primaryTarget = joinPath(targetDir, filename);
        ReentrantLock lock = lockForTarget(primaryTarget);
        lock.lock();
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                return renameDirectWithoutOverwrite(sftpClient, sourcePath, targetDir, filename, primaryTarget);
            }
            String target = session.exists(primaryTarget)
                    ? joinPath(targetDir, buildCollisionFreeName(filename, clock.millis(), shortToken()))
                    : primaryTarget;
            return renameClaimAtomically(session, sourcePath, target) ? Optional.of(target) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    boolean renameClaimIntoEnsuredDirectory(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String processingDir,
            String claimedPath
    ) throws IOException {
        boolean usedCache = ensureDirectoryExists(session, processingDir);
        boolean renamed = renameClaimAtomically(session, sourcePath, claimedPath);
        if (!renamed && usedCache) {
            verifiedDirectories.remove(processingDir);
            if (!session.exists(processingDir)) {
                ensureDirectoryExists(session, processingDir);
                renamed = renameClaimAtomically(session, sourcePath, claimedPath);
            } else {
                rememberVerifiedDirectory(processingDir, clock.instant());
            }
        }
        return renamed;
    }

    boolean renameClaimAtomically(Session<SftpClient.DirEntry> session, String sourcePath, String targetPath)
            throws IOException {
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                sftpClient.rename(sourcePath, targetPath);
            } else {
                session.rename(sourcePath, targetPath);
            }
            return true;
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                return false;
            }
            throw ex;
        }
    }

    boolean ensureDirectoryExists(Session<SftpClient.DirEntry> session, String dirPath) throws IOException {
        Instant now = clock.instant();
        Instant expiresAt = verifiedDirectories.get(dirPath);
        if (expiresAt != null && now.isBefore(expiresAt)) {
            return true;
        }
        if (session.exists(dirPath)) {
            rememberVerifiedDirectory(dirPath, now);
            return false;
        }
        // Stage folders are nested (<stage>/<customer>/<type>), so create missing parents first
        String parentDir = parentOf(dirPath);
        if (parentDir != null) {
            ensureDirectoryExists(session, parentDir);
        }
        try {
            session.mkdir(dirPath);
        } catch (IOException ex) {
            if (!session.exists(dirPath)) {
                throw ex;
            }
        }
        rememberVerifiedDirectory(dirPath, now);
        return false;
    }

    void writeIntoEnsuredDirectory(
            Session<SftpClient.DirEntry> session,
            String targetDir,
            String targetPath,
            byte[] payload
    ) throws IOException {
        boolean usedCache = ensureDirectoryExists(session, targetDir);
        try {
            session.write(new ByteArrayInputStream(payload), targetPath);
        } catch (IOException ex) {
            if (usedCache && isMissingFileError(ex)) {
                verifiedDirectories.remove(targetDir);
                ensureDirectoryExists(session, targetDir);
                session.write(new ByteArrayInputStream(payload), targetPath);
                return;
            }
            throw ex;
        }
    }

    void removeBestEffort(
            Session<SftpClient.DirEntry> session,
            String remotePath,
            Throwable primaryFailure
    ) {
        try {
            session.remove(remotePath);
        } catch (IOException | RuntimeException ex) {
            if (!isMissingFileError(ex)) {
                LOGGER.debug("Best-effort cleanup failed for {}: {}", remotePath, ex.getMessage());
                if (primaryFailure != null && primaryFailure != ex) {
                    primaryFailure.addSuppressed(ex);
                }
            }
        }
    }

    /**
     * Attempts to remove the original claimed file after converted delivery succeeded.
     *
     * @return {@code true} when removal failed due to a recoverable transport error (the dead
     *         session has been marked dirty and the caller should retry removal once on a fresh
     *         session), {@code false} otherwise.
     */
    boolean removeClaimedBestEffort(
            Session<SftpClient.DirEntry> session,
            String claimedPath,
            String deliveredPath
    ) {
        try {
            session.remove(claimedPath);
            return false;
        } catch (IOException | RuntimeException ex) {
            if (isMissingFileError(ex)) {
                return false;
            }
            if (SftpSessionRetrySupport.isRecoverableTransportError(ex)) {
                session.dirty();
                LOGGER.debug("SFTP session failed while removing original claim {} after delivering {} ({}); "
                        + "retrying claim removal on a fresh session", claimedPath, deliveredPath, ex.getMessage());
                return true;
            }
            LOGGER.warn("Delivered converted XML to {} but failed to remove original claim {}: {}",
                    deliveredPath, claimedPath, ex.getMessage());
            return false;
        }
    }

    private Optional<String> renameDirectWithoutOverwrite(
            SftpClient sftpClient,
            String sourcePath,
            String targetDir,
            String filename,
            String primaryTarget
    ) throws IOException {
        try {
            sftpClient.rename(sourcePath, primaryTarget);
            return Optional.of(primaryTarget);
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                return Optional.empty();
            }
            if (!isAlreadyExistsError(ex)) {
                throw ex;
            }
            String collisionFreeTarget = joinPath(targetDir, buildCollisionFreeName(filename, clock.millis(), shortToken()));
            try {
                sftpClient.rename(sourcePath, collisionFreeTarget);
                return Optional.of(collisionFreeTarget);
            } catch (IOException retryEx) {
                if (isMissingFileError(retryEx)) {
                    LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                    return Optional.empty();
                }
                throw retryEx;
            }
        }
    }

    private void warnMissingIncomingRootThrottled(String incomingRoot) {
        Instant now = clock.instant();
        Instant lastWarn = lastMissingRootWarnAt.get();
        if ((lastWarn == null || !now.isBefore(lastWarn.plus(MISSING_ROOT_WARN_INTERVAL)))
                && lastMissingRootWarnAt.compareAndSet(lastWarn, now)) {
            LOGGER.warn("SFTP incoming folder '{}' does not exist on sftp-runtime; "
                    + "verify SFTP_RUNTIME_REMOTE_DIR", incomingRoot);
        }
    }

    /**
     * Creates a new, empty folder {@code <parentDir>/<name>}. When that name is already taken (the same
     * file failed before, or another pod creates it at the same moment) a unique
     * {@code <name>_<epochMs>_<token>} folder is created instead, so earlier failures are never mixed.
     */
    String createUniqueDirectory(Session<SftpClient.DirEntry> session, String parentDir, String name)
            throws IOException {
        String preferred = joinPath(parentDir, name);
        String created = preferred;
        if (!tryCreateNewDirectory(session, preferred)) {
            created = joinPath(parentDir, name + "_" + clock.millis() + "_" + shortToken());
            session.mkdir(created);
        }
        rememberVerifiedDirectory(created, clock.instant());
        return created;
    }

    private static boolean tryCreateNewDirectory(Session<SftpClient.DirEntry> session, String dirPath)
            throws IOException {
        if (session.exists(dirPath)) {
            return false;
        }
        try {
            session.mkdir(dirPath);
            return true;
        } catch (IOException ex) {
            if (session.exists(dirPath)) {
                return false;
            }
            throw ex;
        }
    }

    // Parent folder of an absolute path, or null for a top-level folder like /incoming
    private static String parentOf(String dirPath) {
        int lastSlash = dirPath.lastIndexOf('/');
        return lastSlash > 0 ? dirPath.substring(0, lastSlash) : null;
    }

    private void rememberVerifiedDirectory(String dirPath, Instant now) {
        if (verifiedDirectories.size() >= MAX_VERIFIED_DIRECTORIES && !verifiedDirectories.containsKey(dirPath)) {
            verifiedDirectories.entrySet().removeIf(entry -> !now.isBefore(entry.getValue()));
            if (verifiedDirectories.size() >= MAX_VERIFIED_DIRECTORIES) {
                verifiedDirectories.clear();
            }
        }
        verifiedDirectories.put(dirPath, now.plus(VERIFIED_DIR_TTL));
    }

    private ReentrantLock lockForTarget(String targetPath) {
        return renameLockStripes[Math.floorMod(targetPath.hashCode(), renameLockStripes.length)];
    }

    private static ReentrantLock[] createRenameLockStripes() {
        ReentrantLock[] stripes = new ReentrantLock[RENAME_LOCK_STRIPES];
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
        return stripes;
    }
}
