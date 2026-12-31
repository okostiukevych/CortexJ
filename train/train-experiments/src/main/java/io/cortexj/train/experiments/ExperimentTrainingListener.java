package io.cortexj.train.experiments;

import io.cortexj.experiments.Experiment;
import io.cortexj.train.TrainingListener;
import io.cortexj.train.TrainingResult;

/**
 * Streams metrics and records the completed job's manifest in an open experiment.
 * A missing manifest is marked explicitly so its metrics remain observable.
 * The caller owns the experiment and closes it.
 */
public final class ExperimentTrainingListener implements TrainingListener {

    private final Experiment experiment;

    public ExperimentTrainingListener(Experiment experiment) {
        if (experiment == null) {
            throw new IllegalArgumentException("experiment must not be null");
        }
        this.experiment = experiment;
    }

    @Override
    public void onMetric(String jobId, String name, double value) {
        experiment.metric(name, Double.toString(value));
    }

    @Override
    public void onComplete(TrainingResult result) {
        result.manifest().ifPresentOrElse(manifest -> {
            manifest.parameters().forEach(experiment::parameter);
            experiment.parameter("training.schema", manifest.schemaVersion());
            experiment.parameter("training.backend", manifest.backend());
            experiment.parameter("training.dataset", manifest.datasetFingerprint());
            experiment.parameter("training.model", manifest.model().id());
            // Replace stale caller values even when this job has no resolved revision.
            String revision = manifest.model().revision();
            experiment.parameter("training.revision", revision == null ? "" : revision);
            manifest.seeds().forEach((key, value) -> experiment.parameter("seed." + key, value.toString()));
            manifest.parentArtifacts().forEach(parent -> experiment.parameter("training.parent", parent));
            manifest.checksums().forEach((key, value) -> experiment.parameter("checksum." + key, value));
        }, () -> experiment.parameter("training.schema", "unknown"));
        experiment.metric("artifact", result.artifactPath());
    }
}
