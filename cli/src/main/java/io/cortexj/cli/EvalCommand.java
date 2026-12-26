package io.cortexj.cli;

import io.cortexj.CortexJ;
import io.cortexj.eval.EvalReport;
import io.cortexj.eval.runner.EvalRunner;
import io.cortexj.eval.runner.EvalSuiteFile;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.model.ModelHandle;
import java.nio.file.Paths;

final class EvalCommand {
    private EvalCommand() { }

    static int run(CortexJ platform, String[] args) throws Exception {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 2; i < args.length; i++) {
            String option = args[i];
            if (!seen.add(option)) throw new IllegalArgumentException("Duplicate option " + option);
            if ("--offline".equals(option)) continue;
            if (!java.util.Arrays.asList("--model", "--baseline", "--store", "--runtime",
                    "--prefer-runtime", "--limit-mb", "--lockfile").contains(option)) {
                throw new IllegalArgumentException("Unknown eval option " + option);
            }
            if (++i == args.length || args[i].startsWith("--") || args[i].trim().isEmpty()) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
        }
        String model = CortexJMain.optionValue(args, "--model");
        if (args.length < 4 || model == null || model.trim().isEmpty()) {
            throw new IllegalArgumentException("Expected eval <suite.yaml> --model <ref>");
        }
        EvalSuiteFile suite = EvalSuiteFile.load(Paths.get(args[1]));
        String root = CortexJMain.optionValue(args, "--store");
        LocalExperimentStore store = new LocalExperimentStore(root == null
                ? Paths.get(System.getProperty("user.home"), ".cortexj", "experiments") : Paths.get(root));
        try (ModelHandle handle = platform.models().load(CortexJMain.buildRequest(args, model))) {
            return evaluate(suite, store, CortexJMain.optionValue(args, "--baseline"),
                    ModelIdentity.of(handle.descriptor().canonicalId(), handle.plan().resolvedRevision()),
                    handle.plan().selected().runtimeId(), handle.capability(TextGenerationCapability.class));
        }
    }

    static int evaluate(EvalSuiteFile suite, LocalExperimentStore store, String baseline,
                        ModelIdentity model, String backend, TextGenerationCapability capability) {
        EvalReport report = new EvalRunner(suite.graders(), store).run(
                suite.suite(), model, backend, capability, suite.k(), baseline);
        ExperimentRecord run = store.get(report.runId());
        System.out.println(report.toMarkdown());
        for (String artifact : run.artifacts()) System.out.println(artifact);
        return report.passRate() < suite.minimumPassRate()
                || Boolean.parseBoolean(run.metrics().get("regression")) ? 1 : 0;
    }
}
