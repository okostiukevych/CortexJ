package io.cortexj.lab;

import io.cortexj.data.ColType;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FrameChartsTest {
    private static final String NAME = "<t> & '\" (s)";

    private static Frame frame(Double... values) {
        return new SimpleFrame(new Schema(List.of(NAME), List.of(ColType.DOUBLE)),
                List.of(new SimpleColumn<>(NAME, Double.class, Arrays.asList(values))));
    }

    @Test
    void boundariesAndWireFallbackAreDeterministic() {
        var data = frame(-.2, -.1, 0., .1, .2);
        var histogram = ChartRenderer.frameHistogramSvg(data, NAME, 4);
        assertEquals("Histogram: " + NAME + " [-0.2, 0.2], counts = [1, 1, 1, 2]", histogram.plainText());
        var scatter = ChartRenderer.frameScatterPlotSvg(data, NAME, NAME);
        assertEquals(5, scatter.content().split("<circle ").length - 1);
        assertEquals(histogram.content(), ChartRenderer.frameHistogramSvg(data, NAME, 4).content());
        assertEquals(scatter.content(), ChartRenderer.frameScatterPlotSvg(data, NAME, NAME).content());
        for (var display : List.of(histogram, scatter)) {
            assertTrue(display.content().contains("&lt;t&gt; &amp; &#39;&quot; (s)"));
            var copy = Displayable.fromWireToken(display.toWireToken());
            assertEquals(display.content(), copy.content());
            assertEquals(display.plainText(), copy.plainText());
            assertNull(copy.htmlAlternative());
        }
        assertEquals("[image/svg+xml display]", Displayable.svg("<svg/>").plainText());
        assertEquals("hello", Displayable.text("hello").plainText());
    }

    @Test
    void axesKeepIndependentScalesAndRowsStayPaired() {
        var data = new SimpleFrame(new Schema(List.of("s", "m"), List.of(ColType.LONG, ColType.DOUBLE)),
                List.of(new SimpleColumn<>("s", Long.class, List.of(5L, 1L, 3L)),
                        new SimpleColumn<>("m", Double.class, List.of(-10., 90., 15.))));
        var scatter = ChartRenderer.frameScatterPlotSvg(data, "s", "m");
        assertEquals("Scatter: 3 points, x = s [1, 5], y = m [-10.0, 90.0]", scatter.plainText());
        var svg = scatter.content();
        int first = svg.indexOf("cx='660' cy='260'");
        int second = svg.indexOf("cx='180' cy='50'");
        int third = svg.indexOf("cx='420' cy='207'");
        assertTrue(first >= 0 && first < second && second < third, svg);
    }

    @Test
    void constantAndExtremeAxesRemainFinite() {
        var flat = frame(3., 3.);
        assertTrue(ChartRenderer.frameHistogramSvg(flat, NAME, 5).plainText().endsWith("counts = [2]"));
        assertTrue(ChartRenderer.frameScatterPlotSvg(flat, NAME, NAME).content().contains("cx='420' cy='155'"));
        var extremes = frame(-Double.MAX_VALUE, 0., Double.MAX_VALUE);
        assertTrue(ChartRenderer.frameHistogramSvg(extremes, NAME, 2).plainText().endsWith("counts = [1, 2]"));
        assertTrue(ChartRenderer.frameScatterPlotSvg(extremes, NAME, NAME).content().contains("cx='420' cy='155'"));
        var longs = new SimpleFrame(new Schema(List.of("n"), List.of(ColType.LONG)),
                List.of(new SimpleColumn<>("n", Long.class, List.of(Long.MAX_VALUE - 1, Long.MAX_VALUE))));
        assertTrue(ChartRenderer.frameHistogramSvg(longs, "n", 2).plainText().endsWith("counts = [1, 1]"));
    }

    @Test
    void rejectsBadSamplesAndUnboundedOutput() {
        var strings = new SimpleFrame(new Schema(List.of(NAME), List.of(ColType.STRING)),
                List.of(new SimpleColumn<>(NAME, String.class, List.of("1"))));
        for (var data : List.of(frame(), strings, frame(1., null), frame(Double.NaN), frame(Double.NEGATIVE_INFINITY))) {
            assertThrows(IllegalArgumentException.class, () -> ChartRenderer.frameHistogramSvg(data, NAME, 2));
            assertThrows(IllegalArgumentException.class, () -> ChartRenderer.frameScatterPlotSvg(data, NAME, NAME));
        }
        for (int bins : List.of(0, 65)) {
            assertThrows(IllegalArgumentException.class, () -> ChartRenderer.frameHistogramSvg(frame(1.), NAME, bins));
        }
        var values = new Double[4096];
        Arrays.fill(values, Double.MAX_VALUE);
        assertNotNull(ChartRenderer.frameScatterPlotSvg(frame(values), NAME, NAME).toWireToken());
        assertThrows(IllegalArgumentException.class,
                () -> ChartRenderer.frameScatterPlotSvg(frame(new Double[4097]), NAME, NAME));
    }
}
