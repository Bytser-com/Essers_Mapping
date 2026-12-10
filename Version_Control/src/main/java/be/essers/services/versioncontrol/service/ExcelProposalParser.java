package be.essers.services.versioncontrol.service;

import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Component;

import be.essers.services.versioncontrol.domain.dto.ProposalRowDto;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Component
public class ExcelProposalParser {

    // Dutch column names: source field, target field and confidence
    private static final String BRONVELD = "bronveld";
    private static final String DOELVELD = "doelveld";
    private static final String ZEKERHEID = "zekerheid";

    public List<ProposalRowDto> parseProposalRows(InputStream inputStream) {
        if (inputStream == null) {
            return Collections.emptyList();
        }

        try (Workbook workbook = WorkbookFactory.create(inputStream)) {
            Sheet sheet = findMappingSheet(workbook);
            if (sheet == null) {
                return Collections.emptyList();
            }
            return extractRows(sheet);
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("Failed to parse proposal Excel file: " + e.getMessage(), e);
        }
    }

    private Sheet findMappingSheet(Workbook workbook) {
        int sheetCount = workbook.getNumberOfSheets();
        if (sheetCount == 0) {
            return null;
        }

        for (int i = 0; i < sheetCount; i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalize(s.getSheetName());
            if (name.equals("mappingproposal") || name.equals("mappings") || name.equals("proposal")) {
                return s;
            }
        }

        for (int i = 0; i < sheetCount; i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalize(s.getSheetName());
            if (name.contains("mapping") || name.contains("proposal")) {
                return s;
            }
        }

        return workbook.getSheetAt(0);
    }

    private List<ProposalRowDto> extractRows(Sheet sheet) {
        int headerRowIndex = findHeaderRowIndex(sheet);
        Row headerRow = sheet.getRow(headerRowIndex);
        if (headerRow == null) {
            return Collections.emptyList();
        }

        Columns columns = new Columns();
        for (Cell cell : headerRow) {
            String val = getCellString(cell);
            if (val != null) {
                columns.add(normalize(val), cell.getColumnIndex());
            }
        }

        List<ProposalRowDto> result = new ArrayList<>();
        for (int r = headerRowIndex + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            ProposalRowDto proposalRow = row == null || isRowEmpty(row) ? null : readRow(row, columns);
            if (proposalRow != null) {
                result.add(proposalRow);
            }
        }
        return result;
    }

    // One mapping row, or null when none of its columns has a value
    private ProposalRowDto readRow(Row row, Columns columns) {
        String sourceField = firstText(row, columns.sourceField, columns.sourceFullPath);
        String targetField = firstText(row, columns.targetField, columns.targetPath);
        Number score = columns.score >= 0 ? getCellNumber(row.getCell(columns.score)) : null;
        String comment = firstText(row, columns.comment, columns.commentFallback);

        if (sourceField == null && targetField == null && score == null && comment == null) {
            return null;
        }
        return new ProposalRowDto(sourceField, targetField, score, comment);
    }

    // Text of the column, or of the fallback column when it is empty; -1 means the column is not there
    private String firstText(Row row, int column, int fallbackColumn) {
        String value = column >= 0 ? getCellString(row.getCell(column)) : null;
        if (value == null && fallbackColumn >= 0) {
            value = getCellString(row.getCell(fallbackColumn));
        }
        return value;
    }

    /** Column index of each field in the header row; -1 when the column is not there. */
    private static final class Columns {
        private int sourceField = -1;
        private int sourceFullPath = -1;
        private int targetField = -1;
        private int targetPath = -1;
        private int score = -1;
        private int comment = -1;
        private int commentFallback = -1;

        // A header can count for more than one kind of column, so every kind is checked
        void add(String header, int index) {
            addSource(header, index);
            addTarget(header, index);
            addScore(header, index);
            addComment(header, index);
        }

        private void addSource(String header, int index) {
            if (header.equals("sourcefield") || header.equals("sourcefieldname") || header.contains(BRONVELD)) {
                sourceField = index;
            } else if (header.contains("sourcefullpath") || header.contains("sourcesegmentpath") || header.contains("sourcepath")) {
                sourceFullPath = index;
            } else if (sourceField == -1 && header.equals("source")) {
                sourceField = index;
            }
        }

        private void addTarget(String header, int index) {
            if (header.equals("targetfield") || header.equals("targetfieldname") || header.contains(DOELVELD)) {
                targetField = index;
            } else if (header.contains("targetsegmentpath") || header.contains("targetpath")) {
                targetPath = index;
            } else if (targetField == -1 && header.equals("target")) {
                targetField = index;
            }
        }

        private void addScore(String header, int index) {
            if (header.equals("score") || header.startsWith(ZEKERHEID)
                    || (header.startsWith("confidence") && !header.contains("reason"))) {
                score = index;
            }
        }

        private void addComment(String header, int index) {
            if (header.equals("comment") || header.equals("reviewercomment") || header.contains("opmerking")) {
                comment = index;
            } else if (header.equals("confidencereason") || header.equals("reason")) {
                commentFallback = index;
            } else if (commentFallback == -1 && header.equals("evidencesummary")) {
                commentFallback = index;
            }
        }
    }

    private int findHeaderRowIndex(Sheet sheet) {
        int maxRow = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            for (Cell cell : row) {
                String val = getCellString(cell);
                if (val == null) {
                    continue;
                }
                String norm = normalize(val);
                if (norm.contains("sourcefield") || norm.contains("targetfield")
                        || norm.equals("mappingid") || norm.contains(BRONVELD)
                        || norm.contains(DOELVELD) || norm.equals("score") || norm.equals("comment")) {
                    return r;
                }
            }
        }
        return 0;
    }

    private boolean isRowEmpty(Row row) {
        for (Cell cell : row) {
            if (cell != null && cell.getCellType() != CellType.BLANK) {
                String val = getCellString(cell);
                if (val != null && !val.isBlank()) {
                    return false;
                }
            }
        }
        return true;
    }

    private String getCellString(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            type = cell.getCachedFormulaResultType();
        }
        switch (type) {
            case STRING:
                String s = cell.getStringCellValue();
                return (s != null && !s.isBlank()) ? s.trim() : null;
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toString();
                }
                double num = cell.getNumericCellValue();
                if (num == Math.floor(num) && !Double.isInfinite(num)) {
                    return String.valueOf((long) num);
                }
                return String.valueOf(num);
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            default:
                return null;
        }
    }

    private Number getCellNumber(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            type = cell.getCachedFormulaResultType();
        }
        switch (type) {
            case NUMERIC:
                double num = cell.getNumericCellValue();
                if (num == Math.floor(num) && !Double.isInfinite(num)) {
                    return (int) num;
                }
                return num;
            case STRING:
                String s = cell.getStringCellValue();
                if (s == null || s.isBlank()) {
                    return null;
                }
                String clean = s.replace("%", "").trim();
                try {
                    double parsed = Double.parseDouble(clean);
                    if (parsed == Math.floor(parsed) && !Double.isInfinite(parsed)) {
                        return (int) parsed;
                    }
                    return parsed;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            default:
                return null;
        }
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.toLowerCase()
                .replaceAll("[^a-z0-9]", "");
    }
}
