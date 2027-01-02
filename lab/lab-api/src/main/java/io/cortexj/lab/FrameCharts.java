package io.cortexj.lab;

import io.cortexj.data.Column;
import io.cortexj.data.Frame;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;

import static io.cortexj.lab.ChartRenderer.escapeXml;

/** Numeric Frame charts share linear scales, tick labels and a textual summary. */
final class FrameCharts {
    private static final int LEFT = 180, WIDTH = 480, BOTTOM = 260, HEIGHT = 210;

    private FrameCharts() {}

    static Displayable scatter(Frame frame, String x, String y) {
        var xs = axis(frame, x);
        var ys = axis(frame, y);
        if (xs.size() > 4096) throw new IllegalArgumentException("Select at most 4096 points");
        var horizontal = range(xs);
        var vertical = range(ys);
        String summary = "Scatter: " + xs.size() + " points, x = " + x + " " + horizontal
                + ", y = " + y + " " + vertical;
        var svg = axes(x, horizontal, y, vertical);
        for (int i = 0; i < xs.size(); i++) {
            var a = sample(xs, i);
            var b = sample(ys, i);
            svg.append("<circle r='3' fill='#2563eb' fill-opacity='.72' cx='")
                    .append(LEFT + horizontal.pixel(a, WIDTH)).append("' cy='")
                    .append(BOTTOM - vertical.pixel(b, HEIGHT)).append("'><title>")
                    .append(a).append(", ").append(b).append("</title></circle>");
        }
        return Displayable.svg(svg.append("</svg>").toString(), summary);
    }

    static Displayable histogram(Frame frame, String column, int bins) {
        if (bins < 1 || bins > 64) throw new IllegalArgumentException("Expected 1 to 64 bins");
        var values = axis(frame, column);
        var horizontal = range(values);
        var span = horizontal.max.subtract(horizontal.min);
        int[] counts = new int[span.signum() == 0 ? 1 : bins];
        if (counts.length == 1) {
            counts[0] = values.size();
        } else {
            var scale = BigDecimal.valueOf(bins);
            for (int i = 0; i < values.size(); i++) {
                var delta = sample(values, i).subtract(horizontal.min);
                int index = delta.multiply(scale).divide(span, 0, RoundingMode.FLOOR).intValueExact();
                counts[Math.min(index, bins - 1)]++;
            }
        }
        int peak = Arrays.stream(counts).max().orElseThrow();
        var svg = axes(column, horizontal, "Count", new Range(BigDecimal.ZERO, BigDecimal.valueOf(peak)));
        for (int i = 0; i < counts.length; i++) {
            int x = i * WIDTH / counts.length;
            int width = (i + 1) * WIDTH / counts.length - x;
            int height = (int) Math.round(HEIGHT * (double) counts[i] / peak);
            svg.append("<rect fill='#2563eb' x='").append(LEFT + x).append("' y='").append(BOTTOM - height)
                    .append("' width='").append(width - 1).append("' height='").append(height)
                    .append("'><title>Bin ").append(i + 1).append(": ").append(counts[i]).append("</title></rect>");
        }
        return Displayable.svg(svg.append("</svg>").toString(), "Histogram: " + column + " " + horizontal
                + ", counts = " + Arrays.toString(counts));
    }

    private static Column<?> axis(Frame frame, String name) {
        if (frame == null || frame.rowCount() < 1 || name == null || name.isBlank() || name.length() > 48
                || name.codePoints().anyMatch(c -> Character.isISOControl(c)
                || (c >= 0xd800 && c <= 0xdfff) || c == 0xfffe || c == 0xffff)) {
            throw new IllegalArgumentException("Expected a nonempty Frame and a printable axis name of 1–48 characters");
        }
        var column = frame.column(name);
        if (column == null || column.size() != frame.rowCount()) {
            throw new IllegalArgumentException("Invalid column: " + name);
        }
        return column;
    }

    // Preserve adjacent Long values and decimal bin boundaries even at extreme magnitudes.
    private static BigDecimal sample(Column<?> column, int row) {
        Object value = column.get(row);
        if (value instanceof Long n) return BigDecimal.valueOf(n);
        if (value instanceof Number n && Double.isFinite(n.doubleValue())) return BigDecimal.valueOf(n.doubleValue());
        throw new IllegalArgumentException("Expected a finite number in " + column.name() + " at row " + row);
    }

    private static Range range(Column<?> column) {
        BigDecimal min = sample(column, 0), max = min;
        for (int i = 1; i < column.size(); i++) {
            var value = sample(column, i);
            min = min.min(value);
            max = max.max(value);
        }
        return new Range(min, max);
    }

    private record Range(BigDecimal min, BigDecimal max) {
        int pixel(BigDecimal value, int size) {
            if (min.compareTo(max) == 0) return size / 2;
            return value.subtract(min).multiply(BigDecimal.valueOf(size))
                    .divide(max.subtract(min), 0, RoundingMode.HALF_UP).intValueExact();
        }

        @Override public String toString() {
            return "[" + min + ", " + max + "]";
        }
    }

    private static StringBuilder axes(String x, Range xs, String y, Range ys) {
        var svg = new StringBuilder("<svg xmlns='http://www.w3.org/2000/svg' width='760' height='325' "
                + "viewBox='0 0 760 325' font-family='sans-serif' font-size='12' fill='#1f2937'>"
                + "<rect width='100%' height='100%' fill='white'/>"
                + "<path d='M180 50V260H660' stroke='#64748b' fill='none'/>");
        label(svg, LEFT, 26, "start", y);
        label(svg, LEFT + WIDTH / 2, 309, "middle", x);
        if (xs.min.compareTo(xs.max) == 0) {
            label(svg, LEFT + WIDTH / 2, 281, "middle", xs.min.toString());
        } else {
            label(svg, LEFT, 281, "middle", xs.min.toString());
            label(svg, LEFT + WIDTH, 281, "middle", xs.max.toString());
        }
        if (ys.min.compareTo(ys.max) == 0) {
            label(svg, LEFT - 10, BOTTOM - HEIGHT / 2 + 4, "end", ys.min.toString());
        } else {
            label(svg, LEFT - 10, BOTTOM + 4, "end", ys.min.toString());
            label(svg, LEFT - 10, BOTTOM - HEIGHT + 4, "end", ys.max.toString());
        }
        return svg;
    }

    private static void label(StringBuilder svg, int x, int y, String anchor, String text) {
        svg.append("<text x='").append(x).append("' y='").append(y).append("' text-anchor='")
                .append(anchor).append("'>").append(escapeXml(text)).append("</text>");
    }
}
