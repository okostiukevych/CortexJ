package io.cortexj.train;

import io.cortexj.error.CortexJException;
import io.cortexj.meta.ModelIdentity;

import java.util.ArrayList;
import java.util.List;

/**
 * High-level training entry point: validate compatibility and memory
 * BEFORE any expensive work (fail-fast, same policy as runtime
 * planning), then start the job on a backend chosen through the SPI.
 */
public final class TrainingJobs {

    private final List<TrainingBackend> backends;

    public TrainingJobs(List<TrainingBackend> backends) {
        if (backends == null) {
            throw new IllegalArgumentException("backends must not be null");
        }
        this.backends = new ArrayList<TrainingBackend>(backends);
    }

    /**
     * Validates the request against every registered backend and returns
     * the compatibility report: which backends support this run and why
     * the others decline. Available without starting anything.
     */
    public List<TrainingBackend.Support> evaluate(TrainingRequest request) {
        List<String> intentProblems = TrainingRequest.validateIntent(request);
        if (!intentProblems.isEmpty()) {
            throw new CortexJException(io.cortexj.ErrorCode.PLAN_USER_REQUIREMENT_IMPOSSIBLE,
                    "training request is invalid: " + intentProblems);
        }
        List<TrainingBackend.Support> report = new ArrayList<TrainingBackend.Support>();
        for (TrainingBackend backend : backends) {
            report.add(backend.evaluate(request));
        }
        return report;
    }

    /**
     * Runs the training job: picks the best supporting backend (first
     * FULL support wins; explicit backends stay selectable through
     * {@code requireBackend}), validates before allocating, executes.
     */
    public TrainingResult start(TrainingRequest request) {
        return start(request, null);
    }

    /**
     * Runs a composed plan through the same selection (the
     * high-level example shape, minus the Runtime facade the
     * dependency law forbids in the stable api).
     */
    public TrainingResult start(TrainingPlan plan) {
        if (plan == null || plan.request() == null) {
            throw new CortexJException(io.cortexj.ErrorCode.PLAN_USER_REQUIREMENT_IMPOSSIBLE,
                    "training plan is invalid: a request is required");
        }
        TrainingContracts.validatePlan(plan);
        TrainingRequest request = plan.request();
        if ("rank-one-v1".equals(request.parameters().get("adapterMode"))) {
            return fit(plan, null);
        }
        if (TrainingContracts.device(plan) == Device.GPU) {
            throw new UnsupportedOperationException("GPU training is unavailable. Select CPU or AUTO.");
        }
        if (plan.schedule() != null || plan.evaluation() != null || plan.checkpoints() != null) {
            throw new UnsupportedOperationException("Native jobs own scheduling, evaluation and checkpoint cadence");
        }
        // Never substitute a native strategy for arbitrary Java policy objects.
        if (request.data() != null || request.lmData() != null) {
            throw new UnsupportedOperationException("For scalar AdamW use adapterMode=rank-one-v1. "
                    + "For native training use start(TrainingRequest) with explicit backend options.");
        }
        var policy = plan.mixedPrecision();
        return start(request.toBuilder().device(TrainingContracts.device(plan))
                .parameter("requestedPrecision", policy == null ? "F32" : policy.requested().name())
                .parameter("precision", TrainingContracts.precision(plan).effective().name())
                .parameter("optimizer", plan.optimizer().id()).parameter("loss", plan.loss().id()).build());
    }

    public TrainingResult start(TrainingPlan plan, TrainingMemoryPlanner.DeviceProfile profile) {
        TrainingContracts.validatePlan(plan);
        var memory = TrainingMemoryPlanner.estimate(plan, profile);
        if (!memory.fits()) {
            throw new IllegalStateException("Training on " + profile.device() + " needs "
                    + memory.totalRequiredBytes() + " bytes, budget " + profile.availableBytes()
                    + ". Reduce batch=" + profile.batch() + ", sequence=" + profile.sequence()
                    + " or trainable parameters=" + profile.trainableParameters());
        }
        if (profile.device() != Device.CPU) {
            throw new UnsupportedOperationException("Choose a CPU profile for the rank-one training backend");
        }
        return start(plan);
    }

    public TrainingResult fit(TrainingPlan plan, TrainingListener listener) {
        TrainingContracts.validatePlan(plan);
        AdapterTraining.validate(plan);
        String required = plan.request().parameters().get("requireBackend");
        for (TrainingBackend backend : backends) {
            if (backend instanceof AdapterTraining.Provider provider
                    && (required == null || required.equals(backend.id())) && provider.adapterAvailable()) {
                TrainingResult result = AdapterTraining.run(provider, plan, listener);
                notifyListener(listener, result);
                return result;
            }
        }
        throw new CortexJException(io.cortexj.ErrorCode.PLAN_NO_CANDIDATE,
                "no provider supports this training plan", "Enable the DJL engine or configure an adapter worker.");
    }

    /**
     * Runs the training job with a metrics listener: every backend
     * metric is forwarded as it arrives (the Experiments bridge
     * consumes this listener).
     */
    public TrainingResult start(TrainingRequest request, TrainingListener listener) {
        List<String> intentProblems = TrainingRequest.validateIntent(request);
        if (!intentProblems.isEmpty()) {
            throw new CortexJException(io.cortexj.ErrorCode.PLAN_USER_REQUIREMENT_IMPOSSIBLE,
                    "training request is invalid: " + intentProblems);
        }
        String required = request.parameters().get("requireBackend");
        TrainingBackend chosen = null;
        TrainingBackend.Support chosenSupport = null;
        List<String> declines = new ArrayList<String>();
        for (TrainingBackend backend : backends) {
            if (required != null && !required.equals(backend.id())) {
                continue;
            }
            TrainingBackend.Support support = backend.evaluate(request);
            if (support.level() == TrainingBackend.Level.FULL) {
                chosen = backend;
                chosenSupport = support;
                break;
            }
            declines.add(backend.id() + ": " + support.reason());
        }
        if (chosen == null) {
            CortexJException failure = new CortexJException(
                    io.cortexj.ErrorCode.PLAN_NO_CANDIDATE,
                    "no training backend supports this run",
                    "Add a training backend module or relax the request.");
            failure.detail("declines", declines.toString());
            if (required != null) {
                failure.detail("required", required);
            }
            throw failure;
        }
        TrainingResult result = chosen.train(request, chosenSupport, listener).withManifest(request);
        notifyListener(listener, result);
        return result;
    }

    private static void notifyListener(TrainingListener listener, TrainingResult result) {
        if (listener != null) {
            listener.onComplete(result);
        }
    }

    /**
     * Async job lifecycle: runs {@link #start(TrainingRequest,
     * TrainingListener)} on the given executor. Cancellation interrupts
     * the worker thread (best-effort: backends check interruption
     * between epochs, never mid-kernel).
     */
    public java.util.concurrent.CompletionStage<TrainingResult> startAsync(
            TrainingRequest request, java.util.concurrent.Executor executor) {
        return startAsync(request, null, executor);
    }

    public java.util.concurrent.CompletionStage<TrainingResult> startAsync(
            TrainingRequest request, TrainingListener listener,
            java.util.concurrent.Executor executor) {
        if (executor == null) {
            throw new IllegalArgumentException("executor must not be null");
        }
        return java.util.concurrent.CompletableFuture.supplyAsync(
                () -> start(request, listener), executor);
    }

    /**
     * Builds the model identity for a training run: the model id plus the
     * resolved revision carried by the request (null while unresolved).
     */
    public static ModelIdentity identityFor(TrainingRequest request, String revision) {
        return ModelIdentity.of(request.model(), revision);
    }
}
