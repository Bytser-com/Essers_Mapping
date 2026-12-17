package be.pxl.services.runtime.storage;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.springframework.integration.file.remote.session.Session;

import be.pxl.services.runtime.domain.ClaimedInterface;

/**
 * Pure path, filename, filtering, and SFTP error-classification helpers for
 * {@link SftpRuntimeInterfaceStorage}.
 */
final class SftpInterfacePathSupport {

    private static final DateTimeFormatter LOCAL_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(ZoneId.of("Europe/Brussels"));

    static final String INCOMING_DIR = "incoming";
    static final String PROCESSING_DIR = "processing";
    static final String PROCESSED_DIR = "processed";
    static final String ERROR_DIR = "error";
    static final String PROCESSING_SUFFIX = ".processing";
    static final String CONVERTED_TEMP_SUFFIX = ".converted.tmp";
    static final String ERROR_NOTE_SUFFIX = ".error.txt";
    private static final String XML_EXTENSION = ".xml";
    private static final String TEMP_UPLOAD_SUFFIX = ".tmp";
    private static final String PARTIAL_UPLOAD_SUFFIX = ".part";
    private static final long MIN_CLAIM_EPOCH_MILLIS = 1_000_000_000_000L; // 2001-09-09 UTC (13 digits)
    private static final Pattern UNSAFE_LINE_CHARS = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private SftpInterfacePathSupport() {
    }

    static String normalizeRoot(String root) {
        if (root == null || root.isBlank() || "/".equals(root.trim())) {
            return "/";
        }
        String trimmed = root.trim();
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Folder of one stage for one customer and message type: {@code <root>/<stage>/<customer>/<messageType>},
     * for example {@code /incoming/nouryon/inbound}. Each stage has its own top-level folder so SFTP
     * permissions can be set per stage (customers write to incoming/, consumers read processed/).
     */
    static String stageDir(String root, String stage, String customer, String messageType) {
        return joinPath(joinPath(joinPath(root, stage), customer), messageType);
    }

    static String joinPath(String parent, String child) {
        return "/".equals(parent) ? "/" + child : parent + "/" + child;
    }

    static String shortToken() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    /**
     * Format: {@code <filename>.<claimedEpochMs>.<6-char-token>.processing}.
     * Embedding {@code claimedEpochMs} ensures stale-claim recovery is immune to POSIX
     * {@code rename} preserving the original upload {@code mtime}, while keeping filenames concise.
     */
    static String buildClaimedFilename(String filename, Instant claimedAt) {
        return filename + "." + claimedAt.toEpochMilli() + "." + shortToken() + PROCESSING_SUFFIX;
    }

    /**
     * Format: {@code <filename>.<epochMs>.<6-char-token>.converted.tmp}.
     * Written inside {@code processing/} and atomically renamed into {@code processed/}
     * so downstream consumers never observe partial XML writes.
     */
    static String buildConvertedTempFilename(String filename, Instant timestamp) {
        return filename + "." + timestamp.toEpochMilli() + "." + shortToken() + CONVERTED_TEMP_SUFFIX;
    }

    /**
     * {@code "order_1.xml"} at 15:51:03 becomes {@code "order_1_2026-12-10_15-51-03.xml"}: Belgian time,
     * because people read these names, and no {@code ':'} so the file can also be downloaded to Windows.
     */
    static String withLocalTime(String filename, Instant at) {
        return withSuffix(filename, "_" + LOCAL_TIME.format(at));
    }

    /**
     * Name in processed/ that only depends on the upload and always uses the {@code .xml} output
     * extension (the Runtime always converts incoming customer interfaces to H. Essers XML):
     * {@code "interface.xml"} or {@code "interface.edi"} uploaded at 16:07:03 becomes
     * {@code "interface_2026-12-10_16-07-03_3f9a2c.xml"}, with the first 6 hex characters of the
     * SHA-256 of the converted XML content.
     */
    static String deliveryName(String filename, Instant uploadedAt, byte[] content) {
        return stripExtension(filename)
                + "_" + LOCAL_TIME.format(uploadedAt)
                + "_" + shortHash(content)
                + XML_EXTENSION;
    }

    static String stripExtension(String filename) {
        int dotIndex = filename.lastIndexOf('.');
        return dotIndex > 0 ? filename.substring(0, dotIndex) : filename;
    }

    static String shortHash(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return HexFormat.of().formatHex(digest, 0, 3);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    /** {@code "order_1.xml"} with {@code "_2"} becomes {@code "order_1_2.xml"}; the extension stays last. */
    static String withSuffix(String filename, String suffix) {
        int dotIndex = filename.lastIndexOf('.');
        return dotIndex > 0
                ? filename.substring(0, dotIndex) + suffix + filename.substring(dotIndex)
                : filename + suffix;
    }

    static String extractOriginalFilename(String claimedFilename) {
        String body = stripSuffix(claimedFilename, PROCESSING_SUFFIX);
        int tokenDot = body.lastIndexOf('.');
        int epochDot = tokenDot > 0 ? body.lastIndexOf('.', tokenDot - 1) : -1;
        if (epochDot > 0) {
            return body.substring(0, epochDot);
        }
        return body;
    }

    static Optional<Instant> extractEmbeddedTimestamp(SftpClient.DirEntry entry, String suffix) {
        if (entry == null || entry.getFilename() == null) {
            return Optional.empty();
        }
        String body = stripSuffix(entry.getFilename(), suffix);
        int tokenDot = body.lastIndexOf('.');
        int epochDot = tokenDot > 0 ? body.lastIndexOf('.', tokenDot - 1) : -1;
        if (epochDot > 0) {
            Optional<Long> epochMs = parsePlausibleEpochMillis(body.substring(epochDot + 1, tokenDot));
            if (epochMs.isPresent()) {
                return Optional.of(Instant.ofEpochMilli(epochMs.get()));
            }
        }
        return extractModifyTime(entry);
    }

    static String buildErrorNote(ClaimedInterface claimed, String reason, Instant timestamp) {
        String safeReason = sanitizeSingleLine(reason);
        if (safeReason.isEmpty()) {
            safeReason = "Unknown processing error";
        }
        return "timestamp=" + timestamp + "\n"
                + "customer=" + sanitizeSingleLine(claimed.customer()) + "\n"
                + "messageType=" + sanitizeSingleLine(claimed.messageType()) + "\n"
                + "filename=" + sanitizeSingleLine(claimed.filename()) + "\n"
                + "reason=" + safeReason + "\n";
    }

    /**
     * Any safe regular file in {@code incoming/} is eligible once older than {@code cutoff}, except
     * temporary/staging files ({@code .tmp}, {@code .part}, {@code .processing}, {@code .converted.tmp}).
     * When {@code allowedExtensions} is empty, all extensions (including extensionless files) are accepted
     * and actual file-type detection happens on magic bytes when the payload is read; when configured,
     * only filenames matching one of the configured extensions are accepted.
     */
    static boolean isEligibleIncomingFile(
            SftpClient.DirEntry entry,
            Instant cutoff,
            List<String> allowedExtensions
    ) {
        if (!isRegularFile(entry)) {
            return false;
        }
        String filename = entry.getFilename();
        if (!isSafeSegment(filename)
                || isStagingOrTempFilename(filename)
                || !matchesAllowedExtensions(filename, allowedExtensions)) {
            return false;
        }
        return extractModifyTime(entry).map(modified -> !modified.isAfter(cutoff)).orElse(false);
    }

    private static boolean isStagingOrTempFilename(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        return lower.endsWith(TEMP_UPLOAD_SUFFIX)
                || lower.endsWith(PARTIAL_UPLOAD_SUFFIX)
                || lower.endsWith(PROCESSING_SUFFIX)
                || lower.endsWith(CONVERTED_TEMP_SUFFIX);
    }

    private static boolean matchesAllowedExtensions(String filename, List<String> allowedExtensions) {
        if (allowedExtensions == null || allowedExtensions.isEmpty()) {
            return true;
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        for (String extension : allowedExtensions) {
            if (lower.endsWith(extension) && lower.length() > extension.length()) {
                return true;
            }
        }
        return false;
    }

    static boolean isStaleProcessingFile(SftpClient.DirEntry entry, Instant staleCutoff) {
        return isStaleSuffixedFile(entry, PROCESSING_SUFFIX, staleCutoff);
    }

    static boolean isStaleConvertedTempFile(SftpClient.DirEntry entry, Instant staleCutoff) {
        return isStaleSuffixedFile(entry, CONVERTED_TEMP_SUFFIX, staleCutoff);
    }

    private static boolean isStaleSuffixedFile(SftpClient.DirEntry entry, String suffix, Instant staleCutoff) {
        if (!isRegularFile(entry)) {
            return false;
        }
        String filename = entry.getFilename();
        if (!isSafeSegment(filename) || !filename.endsWith(suffix)) {
            return false;
        }
        return extractEmbeddedTimestamp(entry, suffix).map(timestamp -> !timestamp.isAfter(staleCutoff)).orElse(false);
    }

    static SftpClient.DirEntry[] listDirectoryEntries(Session<SftpClient.DirEntry> session, String dirPath)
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

    static boolean isSafeSegment(String segment) {
        if (segment == null || segment.isBlank() || segment.startsWith(".") || !segment.equals(segment.trim())) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch == '/' || ch == '\\' || Character.isISOControl(ch)) {
                return false;
            }
        }
        return true;
    }

    static boolean isDirectory(SftpClient.DirEntry entry) {
        if (entry == null || entry.getAttributes() == null) {
            return false;
        }
        SftpClient.Attributes attrs = entry.getAttributes();
        return !attrs.isSymbolicLink()
                && (attrs.isDirectory() || attrs.getType() == SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
    }

    static boolean isRegularFile(SftpClient.DirEntry entry) {
        if (entry == null || entry.getAttributes() == null) {
            return false;
        }
        SftpClient.Attributes attrs = entry.getAttributes();
        return !attrs.isSymbolicLink() && !isDirectory(entry);
    }

    static Optional<Instant> extractModifyTime(SftpClient.DirEntry entry) {
        if (entry != null && entry.getAttributes() != null) {
            FileTime modifyTime = entry.getAttributes().getModifyTime();
            if (modifyTime != null) {
                return Optional.of(modifyTime.toInstant());
            }
        }
        return Optional.empty();
    }

    static boolean isMissingFileError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (isDirectMissingCause(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static boolean isAlreadyExistsError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (isDirectAlreadyExistsCause(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static String sanitizeSingleLine(String raw) {
        if (raw == null) {
            return "";
        }
        return UNSAFE_LINE_CHARS.matcher(raw).replaceAll(" ").trim();
    }

    private static String stripSuffix(String filename, String suffix) {
        return filename.endsWith(suffix)
                ? filename.substring(0, filename.length() - suffix.length())
                : filename;
    }

    private static Optional<Long> parsePlausibleEpochMillis(String candidate) {
        if (candidate == null || candidate.length() < 13) {
            return Optional.empty();
        }
        for (int i = 0; i < candidate.length(); i++) {
            if (!Character.isDigit(candidate.charAt(i))) {
                return Optional.empty();
            }
        }
        try {
            long value = Long.parseLong(candidate);
            return value >= MIN_CLAIM_EPOCH_MILLIS ? Optional.of(value) : Optional.empty();
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private static boolean isDirectMissingCause(Throwable cause) {
        if (cause instanceof NoSuchFileException) {
            return true;
        }
        if (cause instanceof SftpException sftpEx
                && sftpEx.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
            return true;
        }
        String message = cause.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("no such file");
    }

    private static boolean isDirectAlreadyExistsCause(Throwable cause) {
        if (cause instanceof FileAlreadyExistsException) {
            return true;
        }
        if (cause instanceof SftpException sftpEx) {
            int status = sftpEx.getStatus();
            return status == SftpConstants.SSH_FX_FILE_ALREADY_EXISTS || status == SftpConstants.SSH_FX_FAILURE;
        }
        return false;
    }
}
