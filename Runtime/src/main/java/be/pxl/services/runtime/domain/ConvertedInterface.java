package be.pxl.services.runtime.domain;

import java.util.Arrays;
import java.util.Objects;

/**
 * Result of converting a claimed customer XML interface using the active mapping package.
 */
public record ConvertedInterface(
        ClaimedInterface source,
        String packageVersion,
        byte[] convertedXml
) {
    public ConvertedInterface {
        Objects.requireNonNull(source, "source must not be null");
        if (packageVersion == null || packageVersion.isBlank()) {
            throw new IllegalArgumentException("packageVersion must not be blank");
        }
        Objects.requireNonNull(convertedXml, "convertedXml must not be null");
        convertedXml = convertedXml.clone();
    }

    @Override
    public byte[] convertedXml() {
        return convertedXml.clone();
    }

    public int convertedXmlLength() {
        return convertedXml.length;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ConvertedInterface(
                ClaimedInterface otherSource,
                String otherPackageVersion,
                byte[] otherConvertedXml))) {
            return false;
        }
        return source.equals(otherSource)
                && packageVersion.equals(otherPackageVersion)
                && Arrays.equals(convertedXml, otherConvertedXml);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(source, packageVersion);
        return 31 * result + Arrays.hashCode(convertedXml);
    }

    @Override
    public String toString() {
        return "ConvertedInterface[source=" + source
                + ", packageVersion=" + packageVersion
                + ", convertedXmlBytes=" + convertedXml.length + "]";
    }
}
