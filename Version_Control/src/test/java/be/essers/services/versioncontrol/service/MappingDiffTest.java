package be.essers.services.versioncontrol.service;

import be.essers.services.versioncontrol.domain.dto.MappingChangeDto;
import be.essers.services.versioncontrol.domain.dto.MappingPackage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MappingDiffTest {

    private static MappingPackage.Mapping mapping(String sourcePath, String targetPath) {
        return new MappingPackage.Mapping(sourcePath, targetPath);
    }

    @Test
    @DisplayName("A source_path that gets another target_path gives one row: klant_naam klantnaam -> klant-naam")
    void compare_example_targetPathRenamed() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("klant_naam", "klantnaam")),
                List.of(mapping("klant_naam", "klant-naam")));

        assertEquals(List.of(new MappingChangeDto("klant_naam", "klantnaam", "klant-naam")), changes);
    }

    @Test
    @DisplayName("A mapping only in the new version is added: oldValue is null")
    void compare_addedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(),
                List.of(mapping("/SRC/DOC_NUM", "/DEST/HEADER/DOC_NUM")));

        assertEquals(List.of(new MappingChangeDto("/SRC/DOC_NUM", null, "/DEST/HEADER/DOC_NUM")), changes);
    }

    @Test
    @DisplayName("A mapping only in the previous version is removed: newValue is null")
    void compare_removedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/DOC_NUM", "/DEST/HEADER/DOC_NUM")),
                List.of());

        assertEquals(List.of(new MappingChangeDto("/SRC/DOC_NUM", "/DEST/HEADER/DOC_NUM", null)), changes);
    }

    @Test
    @DisplayName("A source_path with another target_path is changed")
    void compare_changedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/A", "/DEST/OLD"), mapping("/SRC/B", "/DEST/B")),
                List.of(mapping("/SRC/A", "/DEST/NEW"), mapping("/SRC/B", "/DEST/B")));

        assertEquals(List.of(new MappingChangeDto("/SRC/A", "/DEST/OLD", "/DEST/NEW")), changes);
    }

    @Test
    @DisplayName("One source_path with several target_paths: all target_paths sorted and joined with \", \"")
    void compare_oneSourceSeveralTargets() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/A", "/DEST/X")),
                List.of(mapping("/SRC/A", "/DEST/Z"), mapping("/SRC/A", "/DEST/X"), mapping("/SRC/A", "/DEST/Y")));

        assertEquals(List.of(new MappingChangeDto("/SRC/A", "/DEST/X", "/DEST/X, /DEST/Y, /DEST/Z")), changes);
    }

    @Test
    @DisplayName("Several target_paths in another order are unchanged")
    void compare_severalTargetsInOtherOrder_unchanged() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/A", "/DEST/X"), mapping("/SRC/A", "/DEST/Y")),
                List.of(mapping("/SRC/A", "/DEST/Y"), mapping("/SRC/A", "/DEST/X")));

        assertTrue(changes.isEmpty());
    }

    @Test
    @DisplayName("Mappings without source_path are skipped")
    void compare_mappingsWithoutSourcePathAreSkipped() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping(null, "/DEST/A"), mapping("/SRC/B", "/DEST/B")),
                List.of(mapping(null, "/DEST/C"), mapping("/SRC/B", "/DEST/B")));

        assertTrue(changes.isEmpty());
    }

    @Test
    @DisplayName("A mapping with the same target_path is left out")
    void compare_unchangedMappingsAreLeftOut() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/A", "/DEST/A"), mapping("/SRC/B", "/DEST/B")),
                List.of(mapping("/SRC/B", "/DEST/B"), mapping("/SRC/A", "/DEST/A")));

        assertTrue(changes.isEmpty());
    }

    @Test
    @DisplayName("Two empty versions have no changes")
    void compare_bothEmpty() {
        assertTrue(MappingDiff.compare(List.of(), List.of()).isEmpty());
        assertTrue(MappingDiff.compare(null, null).isEmpty());
    }

    @Test
    @DisplayName("Changes are sorted on source_path")
    void compare_sortedOnSourcePath() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/Z", "/DEST/Z"), mapping("/SRC/M", "/DEST/M")),
                List.of(mapping("/SRC/A", "/DEST/A"), mapping("/SRC/M", "/DEST/M2")));

        assertEquals(List.of("/SRC/A", "/SRC/M", "/SRC/Z"),
                changes.stream().map(MappingChangeDto::mapping).toList());
    }
}
