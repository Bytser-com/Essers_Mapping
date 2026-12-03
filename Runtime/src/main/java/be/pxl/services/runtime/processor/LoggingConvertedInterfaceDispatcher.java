package be.pxl.services.runtime.processor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Fallback;
import org.springframework.stereotype.Component;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.domain.ConvertedInterface;

/**
 * Default fallback dispatcher that logs converted XML interfaces until downstream delivery
 * is registered as the primary {@link ConvertedInterfaceDispatcher} bean.
 */
@Component
@Fallback
public class LoggingConvertedInterfaceDispatcher implements ConvertedInterfaceDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingConvertedInterfaceDispatcher.class);

    @Override
    public void dispatch(ConvertedInterface convertedInterface) {
        if (convertedInterface == null) {
            throw new IllegalArgumentException("convertedInterface must not be null");
        }
        ClaimedInterface source = convertedInterface.source();
        LOGGER.info("Converted customer interface customer={} type={} file={} packageVersion={} outputBytes={}",
                source.customer(),
                source.messageType(),
                source.filename(),
                convertedInterface.packageVersion(),
                convertedInterface.convertedXmlLength());
    }
}
