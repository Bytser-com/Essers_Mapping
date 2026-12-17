package be.pxl.services.runtime.mapping;

import be.pxl.services.runtime.domain.ClaimedInterface;
import be.pxl.services.runtime.mapping.model.MappingPackageDefinition;

/**
 * Pluggable strategy that converts an incoming customer interface of a specific input format
 * (for example XML, EDI, or PDF) into the target H. Essers XML document.
 *
 * <p>Additional input formats can be supported by registering a Spring bean implementing
 * this interface alongside {@link XmlConversionEngine}.
 */
public interface InterfaceConverter {

    /**
     * Canonical lowercase format identifier handled by this converter
     * (for example {@code "xml"}, {@code "edi"}, or {@code "pdf"}).
     */
    String format();

    /**
     * Returns {@code true} when this converter handles the given incoming interface,
     * magic-byte {@code detectedFileType} (from {@link FileTypeDetector}), and active
     * mapping package definition.
     */
    boolean supports(
            ClaimedInterface claimedInterface,
            String detectedFileType,
            MappingPackageDefinition mappingPackage
    );

    /**
     * Converts the raw incoming interface payload into the target H. Essers XML document.
     */
    byte[] convert(byte[] sourceContent, MappingPackageDefinition mappingPackage);
}
