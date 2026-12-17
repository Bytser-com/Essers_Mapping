package be.essers.services.versioncontrol.service;

import java.util.Comparator;
import java.util.regex.Pattern;

/**
 * Compares version strings like "v1", "v2", "v3", "v10", "1.0.0", "v2.1"
 * so that "v10" is correctly considered greater than "v2".
 */
public class VersionComparator implements Comparator<String> {

    public static final VersionComparator INSTANCE = new VersionComparator();

    private static final Pattern NUMBER = Pattern.compile("\\d+");
    private static final Pattern SEPARATORS = Pattern.compile("[._-]");

    @Override
    public int compare(String v1, String v2) {
        if (v1 == null || v2 == null) {
            // null sorts first
            return Boolean.compare(v1 != null, v2 != null);
        }

        String[] parts1 = parts(v1);
        String[] parts2 = parts(v2);
        int length = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < length; i++) {
            int comparison = comparePart(part(parts1, i), part(parts2, i));
            if (comparison != 0) {
                return comparison;
            }
        }
        return 0;
    }

    // "v2.1" -> ["2", "1"]
    private static String[] parts(String version) {
        return SEPARATORS.split(version.trim().replaceFirst("^[vV]", ""));
    }

    // A missing part counts as 0, so "v2" equals "v2.0"
    private static String part(String[] parts, int index) {
        return index < parts.length ? parts[index] : "0";
    }

    // Numbers by value (2 before 10), other text alphabetically ignoring case
    private static int comparePart(String part1, String part2) {
        if (!NUMBER.matcher(part1).matches() || !NUMBER.matcher(part2).matches()) {
            return part1.compareToIgnoreCase(part2);
        }
        try {
            return Integer.compare(Integer.parseInt(part1), Integer.parseInt(part2));
        } catch (NumberFormatException tooLarge) {
            return part1.compareTo(part2);
        }
    }
}
