package io.cortexj.lab;

import io.cortexj.data.Column;
import io.cortexj.data.Frame;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM SVG and HTML renderers for CortexJ Lab / Notebook cells (#202).
 *
 * <p>Emits {@link Displayable} payloads ({@code image/svg+xml} and
 * {@code text/html}) suitable for Jupyter {@code display_data} messages
 * without any Python or native plotting dependencies.</p>
 */
public final class ChartRenderer {

    private ChartRenderer() {
    }

    /**
     * Renders a bar chart as {@code image/svg+xml}.
     */
    public static Displayable barChartSvg(String title, List<String> labels, double[] values) {
        if (labels == null || values == null || labels.isEmpty() || labels.size() != values.length) {
            throw new IllegalArgumentException("labels and values must be non-empty and have the same length");
        }
        double max = 0.0;
        for (double v : values) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("chart values must be finite");
            }
            max = Math.max(max, Math.abs(v));
        }
        if (max == 0.0) {
            max = 1.0;
        }
        int width = Math.max(360, labels.size() * 64 + 80);
        int height = 260;
        int plotTop = 40;
        int plotBottom = 210;
        int plotHeight = plotBottom - plotTop;
        boolean negative = java.util.Arrays.stream(values).anyMatch(v -> v < 0);
        boolean positive = java.util.Arrays.stream(values).anyMatch(v -> v > 0);
        int extent = negative && positive ? plotHeight / 2 : plotHeight;
        int baseline = negative ? plotBottom - extent : plotBottom;
        int barGap = 12;
        int barWidth = Math.max(16, (width - 80 - barGap * labels.size()) / labels.size());

        StringBuilder svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width)
                .append("\" height=\"").append(height).append("\" viewBox=\"0 0 ")
                .append(width).append(' ').append(height).append("\">");
        svg.append("<rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>");
        if (title != null && !title.isEmpty()) {
            svg.append("<text x=\"").append(width / 2).append("\" y=\"24\" text-anchor=\"middle\" ")
                    .append("font-family=\"sans-serif\" font-size=\"14\" font-weight=\"bold\" fill=\"#1f2937\">")
                    .append(escapeXml(title)).append("</text>");
        }
        svg.append("<line x1=\"40\" y1=\"").append(baseline).append("\" x2=\"").append(width - 20)
                .append("\" y2=\"").append(baseline).append("\" stroke=\"#9ca3af\" stroke-width=\"1\"/>");

        for (int i = 0; i < values.length; i++) {
            double v = values[i];
            int barH = (int) Math.round((Math.abs(v) / max) * extent);
            int x = 50 + i * (barWidth + barGap);
            int y = v < 0 ? baseline : baseline - barH;
            String color = v < 0 ? "#dc2626" : "#2563eb";
            svg.append("<rect x=\"").append(x).append("\" y=\"").append(y)
                    .append("\" width=\"").append(barWidth).append("\" height=\"").append(barH)
                    .append("\" fill=\"").append(color).append("\" rx=\"2\"/>");
            svg.append("<text x=\"").append(x + barWidth / 2).append("\" y=\"").append(v < 0 ? y + barH + 10 : y - 4)
                    .append("\" text-anchor=\"middle\" font-family=\"monospace\" font-size=\"10\" fill=\"#374151\">")
                    .append(String.format(Locale.ROOT, "%.3g", v)).append("</text>");
            svg.append("<text x=\"").append(x + barWidth / 2).append("\" y=\"").append(plotBottom + 27)
                    .append("\" text-anchor=\"middle\" font-family=\"sans-serif\" font-size=\"11\" fill=\"#374151\">")
                    .append(escapeXml(labels.get(i))).append("</text>");
        }
        svg.append("</svg>");
        return Displayable.svg(svg.toString());
    }

    /**
     * Renders a line chart as {@code image/svg+xml}.
     */
    public static Displayable lineChartSvg(String title, double[] xs, double[] ys) {
        if (xs == null || ys == null || xs.length < 2 || xs.length != ys.length) {
            throw new IllegalArgumentException("xs and ys must have equal length >= 2");
        }
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < xs.length; i++) {
            if (!Double.isFinite(xs[i]) || !Double.isFinite(ys[i])) {
                throw new IllegalArgumentException("line chart coordinates must be finite");
            }
            minX = Math.min(minX, xs[i]);
            maxX = Math.max(maxX, xs[i]);
            minY = Math.min(minY, ys[i]);
            maxY = Math.max(maxY, ys[i]);
        }
        double spanX = maxX == minX ? 1.0 : (maxX - minX);
        double spanY = maxY == minY ? 1.0 : (maxY - minY);

        if (!Double.isFinite(spanX) || !Double.isFinite(spanY)) {
            throw new IllegalArgumentException("Line range exceeds floating-point precision");
        }
        int width = 480;
        int height = 260;
        int left = 50;
        int right = width - 24;
        int top = 40;
        int bottom = height - 40;

        StringBuilder points = new StringBuilder();
        for (int i = 0; i < xs.length; i++) {
            double px = left + ((xs[i] - minX) / spanX) * (right - left);
            double py = bottom - ((ys[i] - minY) / spanY) * (bottom - top);
            if (i > 0) {
                points.append(' ');
            }
            points.append(String.format(Locale.ROOT, "%.1f,%.1f", px, py));
        }

        StringBuilder svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width)
                .append("\" height=\"").append(height).append("\" viewBox=\"0 0 ")
                .append(width).append(' ').append(height).append("\">");
        svg.append("<rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>");
        if (title != null && !title.isEmpty()) {
            svg.append("<text x=\"").append(width / 2).append("\" y=\"24\" text-anchor=\"middle\" ")
                    .append("font-family=\"sans-serif\" font-size=\"14\" font-weight=\"bold\" fill=\"#1f2937\">")
                    .append(escapeXml(title)).append("</text>");
        }
        svg.append("<line x1=\"").append(left).append("\" y1=\"").append(bottom)
                .append("\" x2=\"").append(right).append("\" y2=\"").append(bottom)
                .append("\" stroke=\"#9ca3af\" stroke-width=\"1\"/>");
        svg.append("<line x1=\"").append(left).append("\" y1=\"").append(top)
                .append("\" x2=\"").append(left).append("\" y2=\"").append(bottom)
                .append("\" stroke=\"#9ca3af\" stroke-width=\"1\"/>");
        svg.append("<polyline fill=\"none\" stroke=\"#2563eb\" stroke-width=\"2\" points=\"")
                .append(points).append("\"/>");
        svg.append("</svg>");
        return Displayable.svg(svg.toString());
    }

    /**
     * Renders experiment metrics (name -> numeric value) as an SVG bar chart.
     */
    public static Displayable experimentChartSvg(io.cortexj.experiments.ExperimentRecord run) {
        Map<String, Double> values = new java.util.LinkedHashMap<>();
        run.metrics().forEach((key, value) -> {
            try {
                values.put(key, Double.valueOf(value));
            } catch (NumberFormatException ignored) {
                // Textual metrics such as regression labels are not numeric samples.
            }
        });
        return metricsChartSvg(run.name(), values);
    }

    public static Displayable metricsChartSvg(String title, Map<String, Double> metrics) {
        if (metrics == null || metrics.isEmpty()) {
            throw new IllegalArgumentException("metrics must not be empty");
        }
        List<String> labels = new ArrayList<>(metrics.size());
        double[] values = new double[metrics.size()];
        int idx = 0;
        for (Map.Entry<String, Double> entry : metrics.entrySet()) {
            labels.add(entry.getKey());
            if (entry.getValue() == null) throw new IllegalArgumentException("Missing metric");
            values[idx++] = entry.getValue();
        }
        return barChartSvg(title, labels, values);
    }

    /**
     * Renders a {@link Frame} column pair as an SVG bar chart.
     */
    public static Displayable frameBarChartSvg(Frame frame, String labelColumn, String valueColumn) {
        if (frame == null || labelColumn == null || valueColumn == null) {
            throw new IllegalArgumentException("frame, labelColumn and valueColumn must not be null");
        }
        Column<?> labelsCol = frame.column(labelColumn);
        Column<?> valuesCol = frame.column(valueColumn);
        int rows = labelsCol.size();
        List<String> labels = new ArrayList<>(rows);
        double[] values = new double[rows];
        for (int i = 0; i < rows; i++) {
            Object lbl = labelsCol.get(i);
            Object val = valuesCol.get(i);
            labels.add(lbl == null ? "" : lbl.toString());
            if (!(val instanceof Number number)) throw new IllegalArgumentException("Missing or non-numeric value at row " + i);
            values[i] = number.doubleValue();
        }
        return barChartSvg(valueColumn + " by " + labelColumn, labels, values);
    }

    /** Plots up to 4096 finite numeric pairs in Frame order. Axis names include any units. */
    public static Displayable frameScatterPlotSvg(Frame frame, String xColumn, String yColumn) {
        return FrameCharts.scatter(frame, xColumn, yColumn);
    }

    /** Counts finite numeric values in 1–64 equal-width bins. Only the last bin includes its upper edge. */
    public static Displayable frameHistogramSvg(Frame frame, String column, int bins) {
        return FrameCharts.histogram(frame, column, bins);
    }

    /**
     * Renders a 2D numeric matrix or tensor slice as an SVG heatmap image.
     */
    public static Displayable matrixHeatmapSvg(String title, double[][] matrix) {
        if (matrix == null || matrix.length == 0 || matrix[0] == null || matrix[0].length == 0) {
            throw new IllegalArgumentException("matrix must be non-empty");
        }
        int rows = matrix.length;
        int cols = matrix[0].length;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double[] row : matrix) {
            if (row == null || row.length != cols) {
                throw new IllegalArgumentException("matrix must be rectangular");
            }
            for (double v : row) {
                if (!Double.isFinite(v)) {
                    throw new IllegalArgumentException("matrix values must be finite");
                }
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
        }
        double span = max == min ? 1.0 : (max - min);
        if (!Double.isFinite(span)) throw new IllegalArgumentException("Matrix range exceeds floating-point precision");
        int cell = 28;
        int padTop = (title != null && !title.isEmpty()) ? 34 : 10;
        int width = cols * cell + 20;
        int height = rows * cell + padTop + 10;

        StringBuilder svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width)
                .append("\" height=\"").append(height).append("\" viewBox=\"0 0 ")
                .append(width).append(' ').append(height).append("\">");
        svg.append("<rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>");
        if (title != null && !title.isEmpty()) {
            svg.append("<text x=\"").append(width / 2).append("\" y=\"22\" text-anchor=\"middle\" ")
                    .append("font-family=\"sans-serif\" font-size=\"13\" font-weight=\"bold\" fill=\"#1f2937\">")
                    .append(escapeXml(title)).append("</text>");
        }
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                double norm = (matrix[r][c] - min) / span;
                int shade = (int) Math.round((1.0 - norm) * 230);
                int red = Math.max(20, Math.min(255, shade));
                int green = Math.max(40, Math.min(255, shade + 15));
                int blue = 240;
                String fill = String.format(Locale.ROOT, "#%02x%02x%02x", red, green, blue);
                svg.append("<rect x=\"").append(10 + c * cell).append("\" y=\"").append(padTop + r * cell)
                        .append("\" width=\"").append(cell - 1).append("\" height=\"").append(cell - 1)
                        .append("\" fill=\"").append(fill).append("\"/>");
            }
        }
        svg.append("</svg>");
        return Displayable.svg(svg.toString());
    }

    /**
     * Wraps an SVG or text {@link Displayable} inside an HTML card container
     * ({@code text/html}).
     */
    public static Displayable htmlCard(String title, Displayable body) {
        if (body == null) {
            throw new IllegalArgumentException("body must not be null");
        }
        String renderedBody = "image/svg+xml".equals(body.mimeType())
                ? body.content()
                : "<pre>" + escapeXml(body.content()) + "</pre>";
        String html = "<div class=\"cortexj-card\" style=\"border:1px solid #e5e7eb;border-radius:8px;padding:12px;font-family:sans-serif;\">"
                + (title != null && !title.isEmpty() ? "<h4 style=\"margin:0 0 8px 0;\">" + escapeXml(title) + "</h4>" : "")
                + renderedBody
                + "</div>";
        return Displayable.html(html);
    }

    static String escapeXml(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
