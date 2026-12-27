package io.cortexj.autograd;

import io.cortexj.error.CortexJException;
import io.cortexj.tensor.Tensor;

import java.util.Arrays;
import java.util.List;

/**
 * One node of the tape: output, inputs and the backward rule returning
 * the gradient per input. Built by the tracked ops; custom rules use
 * the same shape (ADR-026).
 */
public final class TapeNode {

    private final Variable output;
    private final List<Variable> inputs;
    private final Backward backward;
    private final SavedTensor[] saved;

    private static final class SavedTensor {
        private final Tensor tensor;
        private final long version;
        private final double[] snapshot;

        SavedTensor(Tensor tensor) {
            this.tensor = tensor;
            version = tensor.mutationVersion();
            // Older providers may expose their backing array from toArray().
            snapshot = version < 0 ? tensor.toArray().clone() : null;
        }

        void validate() {
            boolean unchanged = snapshot == null
                    ? tensor.mutationVersion() == version
                    : Arrays.equals(snapshot, tensor.toArray());
            if (!unchanged) {
                throw new CortexJException("CORTEXJ-TENSOR-0006",
                        "a tensor used by the forward pass changed before backward",
                        "Recompute the forward pass after modifying tensors or their views.");
            }
        }
    }

    TapeNode(Variable output, List<Variable> inputs, Backward backward) {
        this.output = output;
        this.inputs = List.copyOf(inputs);
        this.backward = backward;
        saved = new SavedTensor[inputs.size() + 1];
        saved[0] = new SavedTensor(output.data());
        for (int i = 0; i < inputs.size(); i++) {
            saved[i + 1] = new SavedTensor(inputs.get(i).data());
        }
    }

    void validateForward() {
        for (SavedTensor tensor : saved) {
            tensor.validate();
        }
    }

    public Variable output() {
        return output;
    }

    public List<Variable> inputs() {
        return inputs;
    }

    public void applyBackward(double[] gradOutput) {
        if (gradOutput == null) {
            // the output gradient was never seeded: nothing to propagate
            return;
        }
        // A hook on a downstream node could have changed a saved value.
        validateForward();
        double[][] gradInputs = backward.apply(gradOutput);
        if (gradInputs == null) {
            return;
        }
        for (int i = 0; i < inputs.size() && i < gradInputs.length; i++) {
            Variable input = inputs.get(i);
            if (input.requiresGradient() && gradInputs[i] != null) {
                input.accumulateGradient(gradInputs[i]);
            }
        }
    }

    /**
     * Custom backward rule: output gradient in, gradients per input out.
     */
    public interface Backward {

        double[][] apply(double[] gradOutput);
    }
}
