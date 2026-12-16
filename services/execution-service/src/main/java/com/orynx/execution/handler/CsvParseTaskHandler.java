package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Bounded, RFC-4180 compliant CSV parser node.
 * Supports headers/headerless mode, custom delimiter, quoted fields, escaped quotes (""),
 * max byte size (512 KB), max row limit (5000), and malformed-row reporting.
 */
@Component
public class CsvParseTaskHandler implements TaskHandler {

    public static final int MAX_CSV_BYTES = 524_288;
    public static final int HARD_MAX_ROWS = 5_000;

    @Override
    public String getTaskType() {
        return "CSV_PARSE";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawInput = cfg.get("csv");
        if (!(rawInput instanceof String csvText)) {
            return TaskHandlerResult.nonRetryableFailed("CSV_PARSE requires string 'csv' input");
        }
        byte[] bytes = csvText.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CSV_BYTES) {
            return TaskHandlerResult.nonRetryableFailed("CSV_PARSE input exceeds maximum size of " + MAX_CSV_BYTES + " bytes");
        }

        String delimStr = cfg.get("delimiter") != null ? String.valueOf(cfg.get("delimiter")) : ",";
        if (delimStr.isEmpty() || delimStr.length() > 1) {
            return TaskHandlerResult.nonRetryableFailed("CSV_PARSE delimiter must be a single character");
        }
        char delimiter = delimStr.charAt(0);
        boolean hasHeader = !(cfg.get("hasHeader") instanceof Boolean b) || b;

        int maxRows = HARD_MAX_ROWS;
        if (cfg.get("maxRows") instanceof Number n) {
            maxRows = n.intValue();
        }
        if (maxRows < 1 || maxRows > HARD_MAX_ROWS) {
            return TaskHandlerResult.nonRetryableFailed("CSV_PARSE maxRows must be between 1 and " + HARD_MAX_ROWS);
        }

        List<List<String>> parsedLines;
        try {
            parsedLines = parseCsv(csvText, delimiter, maxRows + (hasHeader ? 1 : 0));
        } catch (IllegalArgumentException ex) {
            return TaskHandlerResult.nonRetryableFailed("CSV_PARSE malformed input: " + ex.getMessage());
        }

        if (parsedLines.isEmpty()) {
            return TaskHandlerResult.ok(Map.of(
                    "headers", List.of(),
                    "rows", List.of(),
                    "rowCount", 0,
                    "malformedRows", List.of()
            ));
        }

        List<String> headers = new ArrayList<>();
        int dataStartIdx = 0;
        if (hasHeader) {
            headers.addAll(parsedLines.get(0));
            dataStartIdx = 1;
        } else {
            int cols = parsedLines.get(0).size();
            for (int c = 0; c < cols; c++) {
                headers.add("col_" + (c + 1));
            }
        }

        List<Map<String, String>> rows = new ArrayList<>();
        List<Map<String, Object>> malformedRows = new ArrayList<>();
        boolean truncated = false;

        for (int i = dataStartIdx; i < parsedLines.size(); i++) {
            if (rows.size() >= maxRows) {
                truncated = true;
                break;
            }
            List<String> line = parsedLines.get(i);
            if (line.size() != headers.size()) {
                malformedRows.add(Map.of(
                        "rowNumber", i + 1,
                        "expectedColumns", headers.size(),
                        "actualColumns", line.size()
                ));
                continue;
            }
            Map<String, String> rowMap = new LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) {
                rowMap.put(headers.get(c), line.get(c));
            }
            rows.add(rowMap);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headers", headers);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        out.put("malformedCount", malformedRows.size());
        out.put("malformedRows", malformedRows);
        out.put("truncated", truncated);
        return TaskHandlerResult.ok(out);
    }

    static List<List<String>> parseCsv(String input, char delimiter, int maxLinesToRead) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;

        int len = input.length();
        for (int i = 0; i < len; i++) {
            char ch = input.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && input.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"') {
                    if (field.length() == 0) {
                        inQuotes = true;
                    } else {
                        throw new IllegalArgumentException("Unexpected quote inside unquoted field");
                    }
                } else if (ch == delimiter) {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (ch == '\r' || ch == '\n') {
                    if (ch == '\r' && i + 1 < len && input.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    if (!(currentRow.size() == 1 && currentRow.get(0).isEmpty())) {
                        rows.add(currentRow);
                        if (rows.size() > maxLinesToRead) {
                            return rows;
                        }
                    }
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }
        if (inQuotes) {
            throw new IllegalArgumentException("Unterminated quoted field");
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }
}
