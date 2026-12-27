package io.cortexj.autograd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * Autograd extension policies (ADR-026): gradient hooks, graph
 * retention, checkpointing/recomputation and release of intermediates.
 * Split from the core tape to keep the graph model focused.
 */
public final class AutogradPolicies {

    private AutogradPolicies() {
    }

    /**
     * Gradient checkpointing over one segment (ADR-026): the forward
     * runs without recording; on backward the segment recomputes (with
     * the same input variables — the body must close over them), the
     * recomputed subgraph's backward runs with the upstream gradient,
     * and the recomputed intermediates are released.
     *
     * <p>Autograd observes external inputs of its operations during forward.
     * Use {@link #checkpoint(Autograd, List, Supplier)} to declare additional
     * variables accessed directly by the body.</p>
     */
    public static Variable checkpoint(Autograd autograd, Supplier<Variable> body) {
        return checkpoint(autograd, List.of(), body);
    }

    /**
     * Gradient checkpointing with explicit boundary {@code inputs} so
     * {@link Autograd#backward(Variable)} includes all upstream producers
     * in topological order and propagates gradients through them.
     */
    public static Variable checkpoint(Autograd autograd, List<Variable> inputs, Supplier<Variable> body) {
        if (!autograd.isRecording()) {
            return autograd.noGrad(body);
        }
        List<Variable> boundaryInputs = inputs == null ? new ArrayList<>() : new ArrayList<>(inputs);
        Variable output = autograd.checkpointForward(boundaryInputs, body);
        boolean requiresGrad = boundaryInputs.isEmpty()
                || boundaryInputs.stream().anyMatch(Variable::requiresGradient);
        Variable tracked = new Variable(output.data(), requiresGrad);
        if (!requiresGrad) {
            return tracked;
        }
        autograd.record(tracked, boundaryInputs, gradOutput -> {
            List<TapeNode> nodes = autograd.tapeNodes();
            int beforeRecompute = autograd.tapeSize();
            try {
                Variable recomputed = body.get();
                List<TapeNode> segment;
                synchronized (nodes) {
                    int afterRecompute = nodes.size();
                    if (afterRecompute <= beforeRecompute) {
                        return null;
                    }
                    segment = new ArrayList<>(nodes.subList(beforeRecompute, afterRecompute));
                }
                recomputed.seedGradient(gradOutput);
                Collections.reverse(segment);
                for (TapeNode node : segment) {
                    node.applyBackward(node.output().gradInternal());
                }
            } finally {
                // release the recomputed intermediates even on exception
                synchronized (nodes) {
                    if (nodes.size() > beforeRecompute) {
                        nodes.subList(beforeRecompute, nodes.size()).clear();
                    }
                }
            }
            return null;
        });
        return tracked;
    }
}
