package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class EvalSuite {

    private final String name;
    private final List<EvalCase> cases;

    public EvalSuite(String name, List<EvalCase> cases) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("EvalSuite name must not be empty");
        }
        this.name = name.trim();
        this.cases = cases == null
                ? Collections.<EvalCase>emptyList()
                : Collections.unmodifiableList(new ArrayList<EvalCase>(cases));
    }

    public String name() {
        return name;
    }

    public List<EvalCase> cases() {
        return new ArrayList<EvalCase>(cases);
    }
}
