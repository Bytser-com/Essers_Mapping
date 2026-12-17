package be.pxl.services.runtime.domain;

import java.time.Instant;

/**
 * Reference to a customer XML interface exclusively claimed by a single runtime pod
 * via atomic rename into {@code processing/}.
 * SFTP names and paths are preserved verbatim without trimming.
 *
 * <p>{@code uploadedAt} is when the customer put the file in {@code incoming/} (its modification time,
 * which a rename keeps), or null when unknown. It stays the same when the file is claimed again after
 * stale-claim recovery, so the same upload always gets the same name in {@code processed/}.
 */
public record ClaimedInterface(
        String customer,
        String messageType,
        String filename,
        String claimedPath,
        Instant uploadedAt
) {
    public ClaimedInterface {
        customer = requireExactNonBlank(customer, "customer");
        messageType = requireExactNonBlank(messageType, "messageType");
        filename = requireExactNonBlank(filename, "filename");
        claimedPath = requireExactNonBlank(claimedPath, "claimedPath");
    }

    /** A claim without a known upload time. */
    public ClaimedInterface(String customer, String messageType, String filename, String claimedPath) {
        this(customer, messageType, filename, claimedPath, null);
    }

    private static String requireExactNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (!value.equals(value.trim())) {
            throw new IllegalArgumentException(field + " must not have leading or trailing whitespace");
        }
        return value;
    }
}
