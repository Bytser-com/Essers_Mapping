package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.MappingChangeDto;
import be.essers.services.versioncontrol.domain.dto.MappingPackage;

import java.util.*;

/**
 * Compares the mappings of two package versions on their target_path; the value of a mapping is its source_path.
 * Unchanged mappings are left out, the result is sorted on target_path.
 */
public final class MappingDiff {

    private MappingDiff() {
    }

    public static List<MappingChangeDto> compare(List<MappingPackage.Mapping> previous,
                                                 List<MappingPackage.Mapping> current) {
        Map<String, String> oldValues = sourceByTarget(previous);
        Map<String, String> newValues = sourceByTarget(current);

        Set<String> targets = new TreeSet<>(oldValues.keySet());
        targets.addAll(newValues.keySet());

        List<MappingChangeDto> changes = new ArrayList<>();
        for (String target : targets) {
            String oldValue = oldValues.get(target);
            String newValue = newValues.get(target);
            boolean unchanged = oldValues.containsKey(target) && newValues.containsKey(target)
                    && Objects.equals(oldValue, newValue);
            if (!unchanged) {
                changes.add(new MappingChangeDto(target, oldValue, newValue));
            }
        }
        return changes;
    }

    // target_path -> source_path; mappings without target_path are skipped, the first one of a target_path wins
    private static Map<String, String> sourceByTarget(List<MappingPackage.Mapping> mappings) {
        Map<String, String> result = new HashMap<>();
        if (mappings == null) {
            return result;
        }
        for (MappingPackage.Mapping mapping : mappings) {
            if (mapping != null && mapping.targetPath() != null && !result.containsKey(mapping.targetPath())) {
                result.put(mapping.targetPath(), mapping.sourcePath());
            }
        }
        return result;
    }
}
