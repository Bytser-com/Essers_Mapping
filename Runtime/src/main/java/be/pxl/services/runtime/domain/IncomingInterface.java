package be.pxl.services.runtime.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * Metadata of an unclaimed customer XML interface discovered in {@code incoming/}.
 * SFTP names and paths are preserved verbatim without trimming so they always match remote paths.
 */
public record IncomingInterface(
        String customer,
        String messageType,
        String filename,
        String remotePath,
        Instant lastModified
) {
    public IncomingInterface {
        customer = DomainValidation.requireExactNonBlank(customer, "customer");
        messageType = DomainValidation.requireExactNonBlank(messageType, "messageType");
        filename = DomainValidation.requireExactNonBlank(filename, "filename");
        remotePath = DomainValidation.requireExactNonBlank(remotePath, "remotePath");
        Objects.requireNonNull(lastModified, "lastModified must not be null");
    }
}
