package io.cortexj.lab;

import java.util.List;

/**
 * One rendered cell: content plus its MIME type (for rich display in
 * notebook frontends; plain {@code text/plain} for terminals).
 */
public final class Displayable {

    private static final int MAX_INLINE_BYTES = 1_048_576;

    private final String mimeType;
    private final String content;

    private final String html;
    private final String plain;

    public Displayable(String mimeType, String content) {
        this(mimeType, content, null);
    }

    private Displayable(String mimeType, String content, String html) {
        this(mimeType, content, html, null);
    }

    private Displayable(String mimeType, String content, String html, String plain) {
        this.html = html;
        this.plain = plain;
        if (mimeType == null || mimeType.isEmpty()) {
            throw new IllegalArgumentException("MIME type must not be empty");
        }
        this.mimeType = mimeType;
        this.content = content == null ? "" : content;
    }

    public String mimeType() {
        return mimeType;
    }

    /** Escaped table representation accompanying the original plain text, if present. */
    public String htmlAlternative() {
        return html;
    }

    public String content() {
        return content;
    }

    public static Displayable text(String content) {
        return new Displayable("text/plain", content);
    }

    public static Displayable svg(String svgMarkup) {
        return new Displayable("image/svg+xml", svgMarkup);
    }

    static Displayable svg(String svgMarkup, String summary) {
        return new Displayable("image/svg+xml", svgMarkup, null, summary);
    }

    /** Readable fallback for rich displays, or the MIME description when none was supplied. */
    public String plainText() {
        if ("text/plain".equals(mimeType)) return content;
        return plain != null ? plain : "[" + mimeType + " display]";
    }

    public static Displayable html(String htmlMarkup) {
        return new Displayable("text/html", htmlMarkup);
    }

    /**
     * Wire prefix allowing a {@link Displayable} produced inside a JShell
     * evaluation JVM to be recognized and emitted as a Jupyter
     * {@code display_data} message with its exact MIME type.
     */
    public static final String WIRE_PREFIX = "CORTEXJ_DISPLAY_V1:";

    /**
     * Encodes this displayable into a single-line ASCII token that survives
     * JShell value serialization and can be decoded by the notebook kernel.
     */
    public String toWireToken() {
        byte[] body = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String extra = plain != null ? plain : html;
        byte[] alternative = extra == null ? new byte[0] : extra.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (body.length > MAX_INLINE_BYTES - alternative.length) {
            throw new IllegalArgumentException("Inline display exceeds 1 MiB");
        }
        var encoder = java.util.Base64.getEncoder();
        return WIRE_PREFIX + mimeType + ":" + encoder.encodeToString(body)
                + (extra == null ? "" : (plain == null ? ":" : ":text/plain:") + encoder.encodeToString(alternative));
    }

    /**
     * Decodes a wire token produced by {@link #toWireToken()}, or returns
     * {@code null} when the text is not a displayable wire token.
     */
    public static Displayable fromWireToken(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        // JShell wraps String values in double quotes when formatting SnippetEvent.value()
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        if (!trimmed.startsWith(WIRE_PREFIX)) {
            return null;
        }
        String rest = trimmed.substring(WIRE_PREFIX.length());
        int sep = rest.indexOf(':');
        if (sep <= 0) {
            return null;
        }
        String mime = rest.substring(0, sep);
        String b64 = rest.substring(sep + 1);
        try {
            String[] parts = b64.split(":", 3);
            var decoder = java.util.Base64.getDecoder();
            var utf8 = java.nio.charset.StandardCharsets.UTF_8;
            if (parts.length == 3) {
                if (!"image/svg+xml".equals(mime) || !"text/plain".equals(parts[1])) return null;
                return svg(new String(decoder.decode(parts[0]), utf8), new String(decoder.decode(parts[2]), utf8));
            }
            String alternative = parts.length == 2 ? new String(decoder.decode(parts[1]), utf8) : null;
            return new Displayable(mime, new String(decoder.decode(parts[0]), utf8), alternative);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    public static Displayable table(io.cortexj.data.Frame frame) {
        StringBuilder rendered = new StringBuilder();
        StringBuilder table = new StringBuilder("<table><thead><tr>");
        List<String> names = frame.schema().names();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                rendered.append(" | ");
            }
            rendered.append(names.get(i));
            table.append("<th>").append(ChartRenderer.escapeXml(names.get(i))).append("</th>");
        }
        rendered.append('\n');
        table.append("</tr></thead><tbody>");
        for (List<String> row : frame.rows()) {
            table.append("<tr>");
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) {
                    rendered.append(" | ");
                }
                String cell = row.get(i) == null ? "<null>" : row.get(i);
                rendered.append(cell);
                table.append("<td>").append(ChartRenderer.escapeXml(cell)).append("</td>");
            }
            rendered.append('\n');
            table.append("</tr>");
        }
        return new Displayable("text/plain", rendered.toString(), table.append("</tbody></table>").toString());
    }

    /**
     * Renders up to 1,000 rows in frame order, starting at a zero-based offset.
     * Both formats show the total and adjacent offsets. At or past the end the
     * page has headers and no rows. The original frame is never copied.
     *
     * @throws IllegalArgumentException for a negative offset, a page size outside
     *         1..1000 or a page exceeding the combined 1 MiB inline limit
     */
    public static Displayable table(io.cortexj.data.Frame frame, int offset, int pageSize) {
        if (offset < 0 || pageSize < 1 || pageSize > 1000) {
            throw new IllegalArgumentException("Use a non-negative offset and a page size from 1 to 1000");
        }
        int total = frame.rowCount();
        int end = (int) Math.min(total, (long) offset + pageSize);
        String range = offset < end ? (offset + 1) + "–" + end : "0";
        String caption = "Rows " + range + " of " + total + " (offset " + offset + ")";
        if (offset > 0 && total > 0) {
            caption += " · previous offset " + Math.max(0, end <= offset ? total - pageSize : offset - pageSize);
        }
        if (end < total) caption += " · next offset " + end;
        TablePage page = new TablePage();
        page.append(caption + "\n", "<table><caption>" + caption + "</caption><thead><tr>");
        var columns = new java.util.ArrayList<io.cortexj.data.Column<?>>();
        for (String name : frame.schema().names()) {
            page.cell(name, columns.isEmpty(), true);
            columns.add(frame.column(name));
        }
        page.append("\n", "</tr></thead><tbody>");
        for (int row = offset; row < end; row++) {
            page.append("", "<tr>");
            for (int col = 0; col < columns.size(); col++) {
                Object value = columns.get(col).get(row);
                page.cell(value == null ? "<null>" : value.toString(), col == 0, false);
            }
            page.append("\n", "</tr>");
        }
        page.append("", "</tbody></table>");
        return new Displayable("text/plain", page.plain.toString(), page.html.toString());
    }

    private static final class TablePage {
        private final StringBuilder plain = new StringBuilder();
        private final StringBuilder html = new StringBuilder();
        private int remaining = MAX_INLINE_BYTES;

        void cell(String value, boolean first, boolean header) {
            // Reject oversized strings before XML escaping or allocating encoded copies.
            if (value.length() > remaining) throw tooLarge();
            String tag = header ? "th" : "td";
            append(first ? value : " | " + value,
                    "<" + tag + ">" + ChartRenderer.escapeXml(value) + "</" + tag + ">");
        }

        void append(String text, String markup) {
            remaining -= text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            remaining -= markup.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (remaining < 0) throw tooLarge();
            plain.append(text);
            html.append(markup);
        }

        private static IllegalArgumentException tooLarge() {
            return new IllegalArgumentException("Table page exceeds 1 MiB. Select fewer columns or rows.");
        }
    }

    public static Displayable plan(io.cortexj.planner.ExecutionPlan plan) {
        return new Displayable("text/plain", plan == null ? "" : plan.explanation());
    }

    /**
     * ASCII bar chart over one numeric column (terminal- and
     * notebook-safe rendering; rich chart widgets are frontends'
     * job, the data contract is this text).
     */
    public static Displayable chart(io.cortexj.data.Frame frame, String column) {
        return chart(frame, column, 40);
    }

    public static Displayable chart(io.cortexj.data.Frame frame, String column, int width) {
        if (frame == null || column == null) {
            throw new IllegalArgumentException("frame and column must not be null");
        }
        io.cortexj.data.Column<?> values = frame.column(column);
        double max = Double.NEGATIVE_INFINITY;
        for (int r = 0; r < values.size(); r++) {
            Object value = values.get(r);
            if (!(value instanceof Number sample) || !Double.isFinite(sample.doubleValue())) {
                throw new IllegalArgumentException("Missing or invalid numeric sample at row " + r);
            }
            max = Math.max(max, Math.abs(sample.doubleValue()));
        }
        if (max <= 0 || width < 8) {
            throw new IllegalArgumentException("chart needs positive values and width >= 8");
        }
        StringBuilder chart = new StringBuilder();
        chart.append(column).append('\n');
        for (int r = 0; r < values.size(); r++) {
            Object value = values.get(r);
            double number = ((Number) value).doubleValue();
            int bars = (int) Math.round(Math.abs(number) / max * (width - 10));
            chart.append(String.format("%8.3f |", number));
            for (int b = 0; b < bars; b++) {
                chart.append(number < 0 ? '-' : '#');
            }
            chart.append('\n');
        }
        return new Displayable("text/plain", chart.toString());
    }
}
