package be.essers.services.versioncontrol.service;

import org.apache.sshd.sftp.client.SftpClient;

import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** Times in the metadata of proposals and packages (ISO 8601) and of files on SFTP. */
final class IsoTimes {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private IsoTimes() {
    }

    /** ISO 8601 time, e.g. 2026-10-22T14:05:00+02:00; a time without timezone is taken as UTC. Null when not ISO. */
    static Instant parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException withoutZone) {
            try {
                return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException notIso) {
                return null;
            }
        }
    }

    /**
     * Date and time as the frontend shows them, {@code {"2026-10-22", "14:05:00"}}, in the timezone of the
     * value itself. Text that is not ISO 8601 is split on "T" or a space as well as possible.
     */
    static String[] dateAndTime(String value) {
        if (value == null || value.isBlank()) {
            return new String[]{null, null};
        }
        String text = value.trim();
        LocalDateTime local = parseLocal(text);
        if (local != null) {
            return new String[]{local.toLocalDate().toString(), local.toLocalTime().format(TIME)};
        }
        return split(text);
    }

    /** Creation time of a file on SFTP, else its last change; null when the server gives neither. */
    static String created(SftpClient.DirEntry entry) {
        if (entry == null || entry.getAttributes() == null) {
            return null;
        }
        FileTime created = entry.getAttributes().getCreateTime();
        return format(created != null ? created : entry.getAttributes().getModifyTime());
    }

    /** Last change of a file on SFTP, or null. */
    static String modified(SftpClient.DirEntry entry) {
        if (entry == null || entry.getAttributes() == null) {
            return null;
        }
        return format(entry.getAttributes().getModifyTime());
    }

    private static String format(FileTime time) {
        return time != null ? time.toInstant().toString() : null;
    }

    // Local date and time of an ISO 8601 value with or without timezone, or null
    private static LocalDateTime parseLocal(String text) {
        try {
            return OffsetDateTime.parse(text).toLocalDateTime();
        } catch (DateTimeParseException withoutZone) {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException notIso) {
                return null;
            }
        }
    }

    private static String[] split(String text) {
        if (text.contains("T")) {
            String[] parts = text.split("T", 2);
            String time = parts[1].trim().replaceAll("([+-]\\d{2}:?\\d{2}|Z)$", "").trim();
            if (time.length() > 8) {
                time = time.substring(0, 8);
            }
            return new String[]{parts[0].trim(), time.isBlank() ? null : time};
        }
        if (text.contains(" ")) {
            String[] parts = text.split(" ", 2);
            return new String[]{parts[0].trim(), parts[1].trim()};
        }
        return new String[]{text, null};
    }
}
