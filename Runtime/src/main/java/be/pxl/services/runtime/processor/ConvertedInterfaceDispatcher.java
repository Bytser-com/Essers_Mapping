package be.pxl.services.runtime.processor;

import be.pxl.services.runtime.domain.ConvertedInterface;

/**
 * Extension point invoked after a claimed customer XML interface has been converted
 * using its active mapping package. Downstream delivery stories plug into this contract.
 */
@FunctionalInterface
public interface ConvertedInterfaceDispatcher {

    void dispatch(ConvertedInterface convertedInterface);

    /**
     * Indicates whether this dispatcher already writes the converted output into {@code processed/}
     * and cleans up the original claimed file in {@code processing/} so {@code InterfacePoller}
     * does not perform a redundant {@code moveToProcessed()} SFTP round-trip.
     */
    default boolean handlesProcessedFinalization() {
        return false;
    }
}
