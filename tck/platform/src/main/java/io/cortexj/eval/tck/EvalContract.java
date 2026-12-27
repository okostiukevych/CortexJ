package io.cortexj.eval.tck;

import io.cortexj.eval.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** A provider supplies a deterministic equality grader for the reference cases. */
public abstract class EvalContract {
    protected abstract Grader equalityGrader();

    @Test
    void identifiersAndSuiteContentsMustBeUnambiguous() {
        EvalCase item = EvalCase.of("one", "question", "answer");
        assertThrows(IllegalArgumentException.class, () -> new EvalSuite("empty", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new EvalSuite("dupe", List.of(item, item)));
        assertThrows(IllegalArgumentException.class, () -> EvalCase.of(" ", "question", ""));
        assertThrows(IllegalArgumentException.class, () -> GradeResult.pass("bad", Double.NaN, ""));
        EvalSuite suite = new EvalSuite("suite", List.of(item));
        suite.cases().clear();
        assertEquals(1, suite.cases().size());
    }

    @Test
    void comparesByCaseIdentityAndRefusesIncomparableReports() {
        EvalCase item = EvalCase.of("one", "question", "answer");
        Grader grader = equalityGrader();
        GradeResult pass = grader.grade(item, "answer", List.of(), 1L);
        GradeResult fail = grader.grade(item, "other", List.of(), 1L);
        assertTrue(pass.passed());
        assertFalse(fail.passed());
        EvalCaseResult a = new EvalCaseResult("one", "", 1, List.of(pass));
        EvalCaseResult b = new EvalCaseResult("one", "", 1, List.of(fail));
        EvalCaseResult c = new EvalCaseResult("two", "", 1, List.of(pass));
        EvalReport old = new EvalReport("suite", "a", List.of(a));
        assertThrows(IllegalArgumentException.class, () -> new EvalReport("suite", "b", List.of(a, a)));
        assertThrows(IllegalArgumentException.class, () -> new EvalReport("suite", "b", List.of(c)).diffAgainst(old));
        RegressionDiff diff = new EvalReport("suite", "b", List.of(b)).diffAgainst(old);
        assertTrue(diff.hasRegression());
        assertEquals(-1d, diff.passRateDelta());
        assertEquals(List.of("one"), diff.regressedCaseIds());
    }
}
