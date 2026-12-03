package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.MappingChangeDto;
import be.essers.services.versioncontrol.domain.dto.MappingPackage;

import java.util.*;

/**
 * Compares the mappings of two package versions on their source_path; the value of a mapping is its target_path.
 * When one source_path maps to several target_paths, the value is all those target_paths sorted and joined with ", ".
 * Mappings without source_path are skipped. Unchanged mappings are left out, the result is sorted on source_path.
 */
public final class MappingDiff {

    private static final String TARGET_SEPARATOR = ", ";

    private MappingDiff() {
    }

    public static List<MappingChangeDto> compare(List<MappingPackage.Mapping> previous,
                                                 List<MappingPackage.Mapping> current) {
        Map<String, String> oldValues = targetsBySource(previous);
        Map<String, String> newValues = targetsBySource(current);

        Set<String> sources = new TreeSet<>(oldValues.keySet());
        sources.addAll(newValues.keySet());

        List<MappingChangeDto> changes = new ArrayList<>();
        for (String source : sources) {
            String oldValue = oldValues.get(source);
            String newValue = newValues.get(source);
            boolean unchanged = oldValues.containsKey(source) && newValues.containsKey(source)
                    && Objects.equals(oldValue, newValue);
            if (!unchanged) {
                changes.add(new MappingChangeDto(source, oldValue, newValue));
            }
        }
        return changes;
    }

    // source_path -> sorted target_paths joined with ", "; mappings without source_path are skipped
    private static Map<String, String> targetsBySource(List<MappingPackage.Mapping> mappings) {
        Map<String, SortedSet<String>> targets = new HashMap<>();
        if (mappings != null) {
            for (MappingPackage.Mapping mapping : mappings) {
                if (mapping == null || mapping.sourcePath() == null) {
                    continue;
                }
                SortedSet<String> set = targets.computeIfAbsent(mapping.sourcePath(), key -> new TreeSet<>());
                if (mapping.targetPath() != null) {
                    set.add(mapping.targetPath());
                }
            }
        }
        Map<String, String> result = new HashMap<>();
        targets.forEach((source, set) -> result.put(source, set.isEmpty() ? null : String.join(TARGET_SEPARATOR, set)));
        return result;
    }
}
