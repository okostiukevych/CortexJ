package io.cortexj.train.experiments;

import io.cortexj.experiments.Experiment;
import io.cortexj.train.TrainingListener;
import io.cortexj.train.TrainingResult;

import java.io.PrintStream;
import java.util.Objects;

/**
 * Records a single training job through {@link ExperimentTrainingListener} and
 * prints progress for one indexed series, such as {@code loss.1}, to a borrowed
 * stream. In a notebook, pass the cell's {@code System.out}.
 *
 * <p>The first sample is immediate. Subsequent lines are at least the requested
 * number of steps apart, except for the last pending sample on success. Steps
 * come from the backend's nonnegative decimal suffix, never a callback count.
 * Repeated or older steps do not advance the display. All metrics still reach
 * the experiment under their original keys.
 *
 * <p>Use one instance per job in try-with-resources. Completion detaches it.
 * Closing early discards pending display output and ignores later callbacks.
 * The caller owns the experiment (including abort on failure) and the stream.
 */
public final class LiveTrainingMetrics implements TrainingListener, AutoCloseable {
    private final String series;
    private final int interval;
    private ExperimentTrainingListener recorder;
    private PrintStream output;
    private String job;
    private long latest = -1;
    private long printed = -1;
    private double value;

    /**
     * @param experiment open destination for all metrics and the final manifest
     * @param series metric prefix without the step suffix, for example {@code loss}
     * @param interval minimum positive distance between displayed steps
     * @param output stream to flush after each progress line
     */
    public LiveTrainingMetrics(Experiment experiment, String series, int interval, PrintStream output) {
        if (series == null || !series.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,63}") || interval < 1) {
            throw new IllegalArgumentException("Expected a metric series and a positive step interval");
        }
        this.series = series;
        this.interval = interval;
        this.output = Objects.requireNonNull(output, "output");
        recorder = new ExperimentTrainingListener(experiment);
    }

    @Override
    public synchronized void onMetric(String jobId, String name, double sample) {
        if (recorder == null) return;
        bind(jobId);
        recorder.onMetric(jobId, name, sample);
        if (!name.startsWith(series + ".")) return;
        int start = series.length() + 1;
        if (start == name.length() || name.charAt(start) < '0' || name.charAt(start) > '9') return;
        long step;
        try {
            step = Long.parseLong(name, start, name.length(), 10);
        } catch (NumberFormatException unindexed) {
            return;
        }
        if (step <= latest) return;
        latest = step;
        value = sample;
        if (printed < 0 || latest - printed >= interval) publish();
    }

    @Override
    public synchronized void onComplete(TrainingResult result) {
        if (recorder == null) return;
        bind(result.jobId());
        try {
            recorder.onComplete(result);
            if (latest > printed) publish();
        } finally {
            close();
        }
    }

    private void bind(String jobId) {
        Objects.requireNonNull(jobId, "jobId");
        if (job == null) job = jobId;
        if (!job.equals(jobId)) throw new IllegalArgumentException("Use a separate listener per job");
    }

    private void publish() {
        printed = latest;
        output.println("step " + latest + "  " + series + "=" + value);
        output.flush();
    }

    @Override
    public synchronized void close() {
        recorder = null;
        output = null;
        job = null;
    }
}
