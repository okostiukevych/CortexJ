package io.cortexj.data.json;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON Lines adapter (ADR-019): one flat JSON object per line becomes
 * a frame row; keys become columns in first-seen order. Nested
 * objects and arrays fail typed (a flat frame cannot hold them).
 * Zero third-party dependencies, no Jackson.
 */
public final class JsonLinesFrame {

    private JsonLinesFrame() {
    }

    public static Frame read(Path path) throws IOException {
        return read(path, null);
    }

    /** Supply the schema when an empty export has no row from which to infer it. */
    public static Frame read(Path path, Schema emptySchema) throws IOException {
        return read(path, emptySchema, true);
    }

    /** Preserve leading zeroes and other textual payloads when loading a text-only suite. */
    public static Frame readText(Path path) throws IOException {
        return read(path, null, false);
    }

    private static Frame read(Path path, Schema emptySchema, boolean infer) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<Map<String, String>> records = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            records.add(parseObject(trimmed, path));
        }
        if (records.isEmpty()) {
            if (emptySchema == null) throw new IOException("JSONL file has no records: " + path);
            List<Column<?>> columns = new ArrayList<>();
            for (int i = 0; i < emptySchema.size(); i++) {
                columns.add(typedColumn(emptySchema.names().get(i), emptySchema.types().get(i), records));
            }
            return new SimpleFrame(emptySchema, columns);
        }
        java.util.LinkedHashSet<String> nameSet = new java.util.LinkedHashSet<>();
        for (Map<String, String> record : records) {
            nameSet.addAll(record.keySet());
        }
        if (nameSet.isEmpty()) return SimpleFrame.emptyRows(records.size());
        List<String> names = new ArrayList<>(nameSet);
        List<ColType> types = new ArrayList<>();
        for (String name : names) {
            types.add(infer ? inferType(records, name) : ColType.STRING);
        }
        List<Column<?>> columns = new ArrayList<>();
        for (int c = 0; c < names.size(); c++) {
            columns.add(typedColumn(names.get(c), types.get(c), records));
        }
        return new SimpleFrame(new Schema(names, types), columns);
    }

    private static ColType inferType(List<Map<String, String>> records, String name) {
        boolean seen = false;
        boolean integer = true;
        boolean decimal = true;
        boolean bool = true;
        for (Map<String, String> record : records) {
            String value = record.get(name);
            if (value == null) {
                continue;
            }
            seen = true;
            if (!("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value))) {
                bool = false;
            }
            try {
                Long.parseLong(value);
            } catch (NumberFormatException notLong) {
                integer = false;
            }
            if (decimal) {
                if (value.isEmpty()) {
                    decimal = false;
                } else {
                    char last = value.charAt(value.length() - 1);
                    if (last == 'd' || last == 'D' || last == 'f' || last == 'F') {
                        decimal = false;
                    } else {
                        try {
                            // A wider column must not round an integer when a fraction appears later.
                            double parsed = Double.parseDouble(value);
                            if (!Double.isFinite(parsed) || Math.abs(parsed) >= 0x1.0p53) {
                                decimal = false;
                            }
                        } catch (NumberFormatException notDouble) {
                            decimal = false;
                        }
                    }
                }
            }
        }
        if (!seen) {
            return ColType.STRING;
        }
        if (bool) {
            return ColType.BOOLEAN;
        }
        if (integer) {
            return ColType.LONG;
        }
        if (decimal) {
            return ColType.DOUBLE;
        }
        return ColType.STRING;
    }

    private static Column<?> typedColumn(String name, ColType type,
                                         List<Map<String, String>> records) {
        switch (type) {
            case LONG: {
                List<Long> values = new ArrayList<>();
                for (Map<String, String> record : records) {
                    String cell = record.get(name);
                    values.add(cell == null ? null : Long.valueOf(cell));
                }
                return new SimpleColumn<Long>(name, Long.class, values);
            }
            case DOUBLE: {
                List<Double> values = new ArrayList<>();
                for (Map<String, String> record : records) {
                    String cell = record.get(name);
                    values.add(cell == null ? null : Double.valueOf(cell));
                }
                return new SimpleColumn<Double>(name, Double.class, values);
            }
            case BOOLEAN: {
                List<Boolean> values = new ArrayList<>();
                for (Map<String, String> record : records) {
                    String cell = record.get(name);
                    values.add(cell == null ? null : Boolean.valueOf(cell));
                }
                return new SimpleColumn<Boolean>(name, Boolean.class, values);
            }
            case STRING:
            default: {
                List<String> values = new ArrayList<>();
                for (Map<String, String> record : records) {
                    values.add(record.get(name));
                }
                return new SimpleColumn<String>(name, String.class, values);
            }
        }
    }

    static Map<String, String> parseObject(String line, Path path) throws IOException {
        String trimmed = line.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new IOException("not a JSON object line in " + path + ": " + abbrev(line));
        }
        Map<String, String> record = new LinkedHashMap<>();
        int i = 1;
        int end = trimmed.length() - 1;
        while (i < end) {
            i = skipWhitespace(trimmed, i);
            if (i >= end) {
                break;
            }
            if (trimmed.charAt(i) != '"') {
                throw new IOException("expected a string key in " + path + ": " + abbrev(line));
            }
            StringBuilder key = new StringBuilder();
            i = readString(trimmed, i, key);
            i = skipWhitespace(trimmed, i);
            expect(trimmed, i, ':', path, line);
            i = skipWhitespace(trimmed, i + 1);
            String value;
            boolean quoted = false;
            if (i < end && trimmed.charAt(i) == '"') {
                quoted = true;
                StringBuilder text = new StringBuilder();
                i = readString(trimmed, i, text);
                value = text.toString();
            } else {
                int start = i;
                while (i < end && trimmed.charAt(i) != ',' && trimmed.charAt(i) != '}') {
                    i++;
                }
                value = trimmed.substring(start, i).trim();
            }
            if (!quoted && (value.startsWith("{") || value.startsWith("["))) {
                throw new IOException("nested values are not flat frames (" + path + "): "
                        + abbrev(line));
            }
            if (record.containsKey(key.toString())) throw new IOException("Duplicate key in " + path);
            if (!quoted && !value.matches("null|true|false|-?(0|[1-9][0-9]*)(\\.[0-9]+)?([Ee][+-]?[0-9]+)?")) {
                throw new IOException("Invalid JSON scalar in " + path);
            }
            if (!quoted && "null".equals(value)) {
                record.put(key.toString(), null);
            } else {
                record.put(key.toString(), value);
            }
            i = skipWhitespace(trimmed, i);
            if (i < end) {
                expect(trimmed, i, ',', path, line);
                i = skipWhitespace(trimmed, i + 1);
                if (i >= end) throw new IOException("Trailing comma in " + path);
            }
        }
        return record;
    }

    private static int skipWhitespace(String text, int i) {
        while (i < text.length()
                && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static int readString(String text, int quote, StringBuilder target) throws IOException {
        int i = quote + 1;
        StringBuilder current = target;
        while (i < text.length()) {
            char ch = text.charAt(i);
            if (ch == '\\') {
                if (i + 1 >= text.length()) {
                    throw new IOException("unterminated escape sequence in string");
                }
                char next = text.charAt(i + 1);
                switch (next) {
                    case '"':
                        current.append('"');
                        i += 2;
                        break;
                    case '\\':
                        current.append('\\');
                        i += 2;
                        break;
                    case '/':
                        current.append('/');
                        i += 2;
                        break;
                    case 'b':
                        current.append('\b');
                        i += 2;
                        break;
                    case 'f':
                        current.append('\f');
                        i += 2;
                        break;
                    case 'n':
                        current.append('\n');
                        i += 2;
                        break;
                    case 'r':
                        current.append('\r');
                        i += 2;
                        break;
                    case 't':
                        current.append('\t');
                        i += 2;
                        break;
                    case 'u':
                        if (i + 6 > text.length()) {
                            throw new IOException("truncated unicode escape in string");
                        }
                        String hex = text.substring(i + 2, i + 6);
                        try {
                            current.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException badHex) {
                            throw new IOException("invalid unicode escape \\u" + hex, badHex);
                        }
                        i += 6;
                        break;
                    default:
                        throw new IOException("Invalid escape in JSON string");
                }
                continue;
            }
            if (ch == '"') {
                return i + 1;
            }
            if (ch < 32) throw new IOException("Control character in JSON string");
            current.append(ch);
            i++;
        }
        throw new IOException("unterminated string");
    }

    private static void expect(String text, int at, char expected, Path path, String line)
            throws IOException {
        if (at >= text.length() || text.charAt(at) != expected) {
            throw new IOException("expected '" + expected + "' in " + path + ": " + abbrev(line));
        }
    }

    private static String abbrev(String line) {
        return line.length() <= 80 ? line : line.substring(0, 80) + "...";
    }
}
