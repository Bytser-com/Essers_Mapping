package be.pxl.services.runtime.processor;

import be.pxl.services.runtime.domain.ClaimedInterface;

/**
 * Extension point invoked for every claimed customer XML interface.
 * Downstream stories (package retrieval, XML mapping conversion, and delivery)
 * plug directly into this contract.
 */
@FunctionalInterface
public interface InterfaceProcessor {

    void process(ClaimedInterface claimedInterface, byte[] xmlContent);

    /**
     * Indicates whether this processor already finalized the claimed interface into {@code processed/}
     * and cleaned up {@code processing/} (avoiding an extra SFTP round-trip in {@code InterfacePoller}).
     */
    default boolean handlesProcessedFinalization() {
        return false;
    }
}
