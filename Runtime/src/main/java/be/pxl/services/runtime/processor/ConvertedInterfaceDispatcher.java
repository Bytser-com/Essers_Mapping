package be.pxl.services.runtime.processor;

import be.pxl.services.runtime.domain.ConvertedInterface;

/**
 * Extension point invoked after a claimed customer XML interface has been converted
 * using its active mapping package. Downstream delivery stories plug into this contract.
 */
@FunctionalInterface
public interface ConvertedInterfaceDispatcher {

    void dispatch(ConvertedInterface convertedInterface);
}
