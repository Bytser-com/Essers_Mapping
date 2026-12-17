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

import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.INCOMING_DIR;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isAlreadyExistsError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isDirectory;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isMissingFileError;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.isSafeSegment;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.joinPath;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.shortToken;
import static be.pxl.services.runtime.storage.SftpInterfacePathSupport.withSuffix;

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
    private static final int MAX_NUMBERED_NAMES = 100;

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
        return SftpInterfacePathSupport.listDirectoryEntries(session, dirPath);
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
            evictAndEnsureDirectories(session, parentDir, targetDir);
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
            // Check first: some SFTP servers (SFTPGo) silently overwrite an existing target on rename
            String target = firstFreeTarget(session, targetDir, filename);
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                return renameDirectWithoutOverwrite(sftpClient, session, sourcePath, targetDir, filename, target);
            }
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
            evictDirectoryAndAncestors(processingDir);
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
        boolean usedParentCache = parentDir != null && ensureDirectoryExists(session, parentDir);
        mkdirWithParentRecovery(session, dirPath, parentDir, usedParentCache);
        rememberVerifiedDirectory(dirPath, now);
        return false;
    }

    private void mkdirWithParentRecovery(
            Session<SftpClient.DirEntry> session,
            String dirPath,
            String parentDir,
            boolean usedParentCache
    ) throws IOException {
        try {
            session.mkdir(dirPath);
        } catch (IOException ex) {
            if (usedParentCache && isMissingFileError(ex)) {
                // Another pod may have removed an empty parent folder (e.g. /processing/<customer>) while cached
                evictDirectoryAndAncestors(parentDir);
                ensureDirectoryExists(session, parentDir);
                mkdirIdempotently(session, dirPath);
            } else if (!session.exists(dirPath)) {
                throw ex;
            }
        }
    }

    private static void mkdirIdempotently(Session<SftpClient.DirEntry> session, String dirPath) throws IOException {
        try {
            session.mkdir(dirPath);
        } catch (IOException retryEx) {
            if (!session.exists(dirPath)) {
                throw retryEx;
            }
        }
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
                evictDirectoryAndAncestors(targetDir);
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
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String targetDir,
            String filename,
            String target
    ) throws IOException {
        try {
            sftpClient.rename(sourcePath, target);
            return Optional.of(target);
        } catch (IOException ex) {
            if (isMissingFileError(ex)) {
                LOGGER.debug("File {} was already moved by another pod/worker", sourcePath);
                return Optional.empty();
            }
            if (!isAlreadyExistsError(ex)) {
                throw ex;
            }
            // Taken between the check and the rename (another pod): pick the next free name
            String nextTarget = firstFreeTarget(session, targetDir, filename);
            try {
                sftpClient.rename(sourcePath, nextTarget);
                return Optional.of(nextTarget);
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
     * file failed twice in the same second, or another pod creates it at the same moment) it tries
     * {@code <name>_2}, {@code <name>_3}, ... so earlier failures are never mixed.
     */
    String createUniqueDirectory(Session<SftpClient.DirEntry> session, String parentDir, String name)
            throws IOException {
        String created = joinPath(parentDir, name);
        int attempt = 1;
        while (!tryCreateNewDirectory(session, created)) {
            attempt++;
            if (attempt > MAX_NUMBERED_NAMES) {
                created = joinPath(parentDir, name + "_" + shortToken());
                session.mkdir(created);
                break;
            }
            created = joinPath(parentDir, name + "_" + attempt);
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

    /**
     * Removes {@code dirPath} and then its parents while they are empty, up to (not including)
     * {@code stageRoot}, e.g. {@code /processing/nouryon/inbound} and {@code /processing/nouryon} but never
     * {@code /processing}. Stops at the first folder that still has content. Best effort: a pod that claims a
     * new file into a folder at the same moment simply recreates it (see renameClaimIntoEnsuredDirectory).
     */
    void removeEmptyFoldersBestEffort(Session<SftpClient.DirEntry> session, String dirPath, String stageRoot) {
        String current = dirPath;
        while (current != null && current.startsWith(stageRoot + "/") && removeIfEmpty(session, current)) {
            current = parentOf(current);
        }
    }

    // Lists first so a folder that still has files is never touched, then removes it
    private boolean removeIfEmpty(Session<SftpClient.DirEntry> session, String dirPath) {
        try {
            for (SftpClient.DirEntry entry : listDirectoryEntries(session, dirPath)) {
                if (!".".equals(entry.getFilename()) && !"..".equals(entry.getFilename())) {
                    return false;
                }
            }
            boolean removed = session.rmdir(dirPath);
            if (removed) {
                verifiedDirectories.remove(dirPath);
            }
            return removed;
        } catch (IOException | RuntimeException ex) {
            LOGGER.debug("Kept folder {}: {}", dirPath, ex.getMessage());
            return false;
        }
    }

    /** Result of {@link #renameToExactName}. */
    enum ExactRename { MOVED, TARGET_EXISTS, SOURCE_MISSING }

    /**
     * Renames {@code sourcePath} to exactly {@code <targetDir>/<filename>}, without picking another name.
     * Only for names that identify the content (see {@code SftpInterfacePathSupport.deliveryName}): if the
     * server replaces an existing file with that name, it is replaced by identical content, and if it refuses,
     * {@link ExactRename#TARGET_EXISTS} tells the caller it was already delivered.
     */
    ExactRename renameToExactName(
            Session<SftpClient.DirEntry> session,
            String sourcePath,
            String parentDir,
            String targetDir,
            String filename
    ) throws IOException {
        boolean usedParentCache = parentDir != null && ensureDirectoryExists(session, parentDir);
        boolean usedCache = ensureDirectoryExists(session, targetDir);
        String target = joinPath(targetDir, filename);
        ExactRename outcome = tryExactRename(session, sourcePath, target);
        if (outcome == ExactRename.SOURCE_MISSING && (usedCache || usedParentCache)) {
            // "No such file" can also mean the cached target folder was removed: recreate it and retry once
            evictAndEnsureDirectories(session, parentDir, targetDir);
            outcome = tryExactRename(session, sourcePath, target);
        }
        return outcome;
    }

    private void evictAndEnsureDirectories(
            Session<SftpClient.DirEntry> session,
            String parentDir,
            String targetDir
    ) throws IOException {
        if (parentDir != null) {
            evictDirectoryAndAncestors(parentDir);
            ensureDirectoryExists(session, parentDir);
        }
        evictDirectoryAndAncestors(targetDir);
        ensureDirectoryExists(session, targetDir);
    }

    private static ExactRename tryExactRename(Session<SftpClient.DirEntry> session, String sourcePath, String target)
            throws IOException {
        try {
            if (session.getClientInstance() instanceof SftpClient sftpClient) {
                sftpClient.rename(sourcePath, target);
            } else {
                session.rename(sourcePath, target);
            }
            return ExactRename.MOVED;
        } catch (IOException ex) {
            if (isAlreadyExistsError(ex)) {
                return ExactRename.TARGET_EXISTS;
            }
            if (isMissingFileError(ex)) {
                return ExactRename.SOURCE_MISSING;
            }
            throw ex;
        }
    }

    // The file name itself when it is free, otherwise name_2, name_3, ... (extension kept last)
    private static String firstFreeTarget(Session<SftpClient.DirEntry> session, String targetDir, String filename)
            throws IOException {
        String target = joinPath(targetDir, filename);
        for (int attempt = 2; session.exists(target); attempt++) {
            if (attempt > MAX_NUMBERED_NAMES) {
                return joinPath(targetDir, withSuffix(filename, "_" + shortToken()));
            }
            target = joinPath(targetDir, withSuffix(filename, "_" + attempt));
        }
        return target;
    }

    // Parent folder of an absolute path, or null for a top-level folder like /incoming
    private static String parentOf(String dirPath) {
        int lastSlash = dirPath.lastIndexOf('/');
        return lastSlash > 0 ? dirPath.substring(0, lastSlash) : null;
    }

    private void evictDirectoryAndAncestors(String dirPath) {
        for (String current = dirPath; current != null; current = parentOf(current)) {
            verifiedDirectories.remove(current);
        }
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
