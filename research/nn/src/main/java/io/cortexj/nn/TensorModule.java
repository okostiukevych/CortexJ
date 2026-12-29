package io.cortexj.nn;

import io.cortexj.autograd.Variable;
import io.cortexj.tensor.Tensor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Base module: registration of parameters/submodules, train/eval mode,
 * state dict, serialization, inspection and notebook-friendly repr.
 * Subclasses register in the constructor and implement forward.
 */
public abstract class TensorModule implements Module {

    private final List<Variable> parameters = new ArrayList<Variable>();
    private final List<Module> submodules = new ArrayList<Module>();
    private final Map<String, Variable> namedParameters = new LinkedHashMap<>();
    private boolean training = true;

    private final Map<String, TensorModule> namedSubmodules = new LinkedHashMap<>();

    private void checkName(String name) {
        if (name == null || name.isBlank() || name.contains(".")
                || namedParameters.containsKey(name) || namedSubmodules.containsKey(name)) {
            throw new IllegalArgumentException("invalid or duplicate module path segment: " + name);
        }
    }

    protected Variable register(String name, Variable parameter) {
        checkName(name);
        if (parameter == null || parameters.contains(parameter)) {
            throw new IllegalArgumentException("expected a distinct parameter");
        }
        parameters.add(parameter);
        namedParameters.put(name, parameter);
        return parameter;
    }

    protected Module register(String name, Module submodule) {
        checkName(name);
        if (!(submodule instanceof TensorModule child) || child.containsModule(this)
                || submodules.contains(child)) {
            throw new IllegalArgumentException("expected a distinct TensorModule subtree");
        }
        namedSubmodules.put(name, child);
        submodules.add(child);
        return child;
    }

    private boolean containsModule(TensorModule other) {
        return this == other || namedSubmodules.values().stream().anyMatch(child -> child.containsModule(other));
    }

    @Override
    public List<Variable> parameters() {
        return Collections.unmodifiableList(parameters);
    }

    @Override
    public List<Module> submodules() {
        return Collections.unmodifiableList(submodules);
    }

    @Override
    public boolean training() {
        return training;
    }

    @Override
    public void training(boolean training) {
        this.training = training;
        for (Module submodule : submodules) {
            submodule.training(training);
        }
    }

    private void collect(String prefix, Map<String, Variable> slots) {
        namedParameters.forEach((name, variable) -> slots.put(prefix + name, variable));
        namedSubmodules.forEach((name, child) -> child.collect(prefix + name + ".", slots));
    }

    private Map<String, Variable> slots() {
        Map<String, Variable> slots = new LinkedHashMap<>();
        collect("", slots);
        if (slots.size() < 2) {
            return slots;
        }
        // Different Variables can borrow one Tensor. Distinct views and external
        // buffers can also overlap, and Tensor exposes no storage range identity.
        var owners = new IdentityHashMap<Tensor, String>();
        for (var entry : slots.entrySet()) {
            Tensor tensor = entry.getValue().data();
            if (tensor.isView() || tensor.mutationVersion() < 0) {
                throw new IllegalArgumentException("multi-parameter state requires owned, versioned storage for "
                        + entry.getKey());
            }
            String previous = owners.put(tensor, entry.getKey());
            if (previous != null) {
                throw new IllegalArgumentException("shared tensor for " + previous + " and " + entry.getKey());
            }
        }
        return slots;
    }

    @Override
    public Map<String, double[]> stateDict() {
        Map<String, double[]> state = new LinkedHashMap<>();
        slots().forEach((name, parameter) -> state.put(name, parameter.data().toArray()));
        return state;
    }

    @Override
    public void loadStateDict(Map<String, double[]> state) {
        var slots = slots();
        if (state == null || !slots.keySet().equals(state.keySet())) {
            throw new IllegalArgumentException("state dict contains missing or unknown parameter names");
        }
        // Validate the entire tree and snapshot storage before the first in-place write.
        record Update(Variable target, double[] before, double[] after) {}
        var updates = new ArrayList<Update>();
        slots.forEach((name, parameter) -> {
            double[] values = state.get(name);
            if (values == null || values.length != parameter.shape().size()) {
                throw new IllegalArgumentException("incorrect state dict length for " + name);
            }
            updates.add(new Update(parameter, parameter.data().toArray(), values.clone()));
        });
        int index = 0;
        try {
            for (; index < updates.size(); index++) {
                Update update = updates.get(index);
                update.target().loadValues(update.after());
            }
        } catch (RuntimeException failure) {
            for (; index >= 0; index--) {
                Update update = updates.get(index);
                try {
                    update.target().loadValues(update.before());
                } catch (RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    /**
     * Notebook-friendly representation: the module tree with parameter
     * counts.
     */
    @Override
    public String repr() {
        StringBuilder tree = new StringBuilder();
        buildRepr(getClass().getSimpleName(), this, 0, tree);
        return tree.toString();
    }

    private static void buildRepr(String name, Module module, int depth, StringBuilder tree) {
        tree.append("  ".repeat(depth)).append(name)
                .append(" (").append(module.parameters().size()).append(" params)\n");
        for (Module submodule : module.submodules()) {
            buildRepr(submodule.getClass().getSimpleName(), submodule, depth + 1, tree);
        }
    }
}
