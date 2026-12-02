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
    @DisplayName("A mapping only in the new version is added: oldValue is null")
    void compare_addedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(),
                List.of(mapping("/SRC/DOC_NUM", "/DEST/HEADER/DOC_NUM")));

        assertEquals(List.of(new MappingChangeDto("/DEST/HEADER/DOC_NUM", null, "/SRC/DOC_NUM")), changes);
    }

    @Test
    @DisplayName("A mapping only in the previous version is removed: newValue is null")
    void compare_removedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/DOC_NUM", "/DEST/HEADER/DOC_NUM")),
                List.of());

        assertEquals(List.of(new MappingChangeDto("/DEST/HEADER/DOC_NUM", "/SRC/DOC_NUM", null)), changes);
    }

    @Test
    @DisplayName("A mapping with another source_path is changed, also from or to an empty source_path")
    void compare_changedMapping() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/OLD", "/DEST/A"), mapping(null, "/DEST/B"), mapping("/SRC/C", "/DEST/C")),
                List.of(mapping("/SRC/NEW", "/DEST/A"), mapping("/SRC/B", "/DEST/B"), mapping(null, "/DEST/C")));

        assertEquals(List.of(
                new MappingChangeDto("/DEST/A", "/SRC/OLD", "/SRC/NEW"),
                new MappingChangeDto("/DEST/B", null, "/SRC/B"),
                new MappingChangeDto("/DEST/C", "/SRC/C", null)
        ), changes);
    }

    @Test
    @DisplayName("A mapping with the same source_path is left out, also when the source_path is empty in both")
    void compare_unchangedMappingsAreLeftOut() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/A", "/DEST/A"), mapping(null, "/DEST/B")),
                List.of(mapping(null, "/DEST/B"), mapping("/SRC/A", "/DEST/A")));

        assertTrue(changes.isEmpty());
    }

    @Test
    @DisplayName("Two empty versions have no changes")
    void compare_bothEmpty() {
        assertTrue(MappingDiff.compare(List.of(), List.of()).isEmpty());
        assertTrue(MappingDiff.compare(null, null).isEmpty());
    }

    @Test
    @DisplayName("Changes are sorted on target_path")
    void compare_sortedOnTargetPath() {
        List<MappingChangeDto> changes = MappingDiff.compare(
                List.of(mapping("/SRC/Z", "/DEST/Z"), mapping("/SRC/M", "/DEST/M")),
                List.of(mapping("/SRC/A", "/DEST/A"), mapping("/SRC/M2", "/DEST/M")));

        assertEquals(List.of("/DEST/A", "/DEST/M", "/DEST/Z"),
                changes.stream().map(MappingChangeDto::mapping).toList());
    }
}
