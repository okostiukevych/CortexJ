package io.cortexj.data.csv;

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
import java.util.List;

public final class CsvFrame {

    private CsvFrame() {
    }

    public static Frame read(Path path) throws IOException {
        String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        List<List<String>> records = parse(content);
        if (records.isEmpty()) {
            throw new IOException("CSV has no header row: " + path);
        }
        List<String> header = records.get(0);
        List<List<String>> body = records.subList(1, records.size());
        if (header.contains(null) || new java.util.HashSet<>(header).size() != header.size()) {
            throw new IOException("Missing or duplicate column name in CSV record 1: " + path);
        }
        for (int index = 0; index < body.size(); index++) {
            List<String> row = body.get(index);
            if (row.size() != header.size()) {
                throw new IOException("CSV record " + (index + 2) + " has " + row.size() + " cells, header has "
                        + header.size() + ": " + path);
            }
        }
        List<ColType> types = inferTypes(header.size(), body);
        List<Column<?>> columns = new ArrayList<Column<?>>(header.size());
        for (int c = 0; c < header.size(); c++) {
            columns.add(column(header.get(c), types.get(c), body, c));
        }
        return new SimpleFrame(new Schema(header, types), columns);
    }

    private static Column<?> column(String name, ColType type, List<List<String>> body, int index) {
        switch (type) {
            case LONG: {
                List<Long> values = new ArrayList<Long>(body.size());
                for (List<String> row : body) {
                    String cell = row.get(index);
                    values.add(cell == null ? null : Long.valueOf(cell));
                }
                return new SimpleColumn<Long>(name, Long.class, values);
            }
            case DOUBLE: {
                List<Double> values = new ArrayList<Double>(body.size());
                for (List<String> row : body) {
                    String cell = row.get(index);
                    values.add(cell == null ? null : Double.valueOf(cell));
                }
                return new SimpleColumn<Double>(name, Double.class, values);
            }
            case BOOLEAN: {
                List<Boolean> values = new ArrayList<Boolean>(body.size());
                for (List<String> row : body) {
                    String cell = row.get(index);
                    values.add(cell == null ? null : Boolean.valueOf(cell));
                }
                return new SimpleColumn<Boolean>(name, Boolean.class, values);
            }
            case STRING:
            default: {
                List<String> values = new ArrayList<String>(body.size());
                for (List<String> row : body) {
                    values.add(row.get(index));
                }
                return new SimpleColumn<String>(name, String.class, values);
            }
        }
    }

    private static List<ColType> inferTypes(int width, List<List<String>> body) {
        List<ColType> types = new ArrayList<ColType>(width);
        for (int c = 0; c < width; c++) {
            boolean bool = true;
            boolean integer = true;
            boolean decimal = true;
            boolean seen = false;
            for (List<String> row : body) {
                String cell = row.get(c);
                if (cell == null) continue;
                if (cell.isEmpty()) {
                    // A quoted empty field is text even alongside numbers or booleans.
                    bool = integer = decimal = false;
                    break;
                }
                seen = true;
                if (!("true".equalsIgnoreCase(cell) || "false".equalsIgnoreCase(cell))) {
                    bool = false;
                }
                try {
                    Long.parseLong(cell);
                } catch (NumberFormatException notLong) {
                    integer = false;
                }
                if (decimal) {
                    char last = cell.charAt(cell.length() - 1);
                    if (last == 'd' || last == 'D' || last == 'f' || last == 'F') {
                        decimal = false;
                    } else {
                        try {
                            // A wider column must not round an integer when a fraction appears later.
                            double parsed = Double.parseDouble(cell);
                            if (!Double.isFinite(parsed) || Math.abs(parsed) >= 0x1.0p53) {
                                decimal = false;
                            }
                        } catch (NumberFormatException notDouble) {
                            decimal = false;
                        }
                    }
                }
            }
            if (!seen) {
                types.add(ColType.STRING);
            } else if (bool) {
                types.add(ColType.BOOLEAN);
            } else if (integer) {
                types.add(ColType.LONG);
            } else if (decimal) {
                types.add(ColType.DOUBLE);
            } else {
                types.add(ColType.STRING);
            }
        }
        return types;
    }

    private enum State { START, TEXT, QUOTED, AFTER_QUOTE }

    static List<List<String>> parse(String content) throws IOException {
        List<List<String>> records = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        State state = State.START;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (state == State.QUOTED) {
                if (ch == '"') state = State.AFTER_QUOTE;
                else cell.append(ch);
            } else if (ch == ',' || ch == '\r' || ch == '\n') {
                row.add(state == State.START ? null : cell.toString());
                cell.setLength(0);
                state = State.START;
                if (ch != ',') {
                    if (ch == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') i++;
                    records.add(row);
                    row = new ArrayList<>();
                }
            } else if (ch == '"') {
                if (state == State.TEXT) throw invalidQuote(records.size() + 1);
                if (state == State.AFTER_QUOTE) cell.append('"');
                state = State.QUOTED;
            } else {
                if (state == State.AFTER_QUOTE) throw invalidQuote(records.size() + 1);
                cell.append(ch);
                state = State.TEXT;
            }
        }
        if (state == State.QUOTED) throw invalidQuote(records.size() + 1);
        if (state != State.START || !row.isEmpty()) {
            row.add(state == State.START ? null : cell.toString());
            records.add(row);
        }
        return records;
    }

    private static IOException invalidQuote(int record) {
        return new IOException("Invalid quoting in CSV record " + record);
    }
}
