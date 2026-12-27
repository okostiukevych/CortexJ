package io.cortexj.eval.runner;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.cortexj.data.Frame;
import io.cortexj.data.json.JsonLinesFrame;
import io.cortexj.data.parquet.ParquetFrame;
import io.cortexj.eval.EvalCase;
import io.cortexj.eval.EvalSuite;
import io.cortexj.eval.Grader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Local YAML suite descriptor pointing to a flat JSONL or Parquet dataset. */
public final class EvalSuiteFile {
    private final EvalSuite suite;
    private final List<Grader> graders;
    private final int k;
    private final double minimum;

    private EvalSuiteFile(EvalSuite suite, List<Grader> graders, int k, double minimum) {
        this.suite = suite;
        this.graders = List.copyOf(graders);
        this.k = k;
        this.minimum = minimum;
    }

    public EvalSuite suite() { return suite; }
    public List<Grader> graders() { return graders; }
    public int k() { return k; }
    public double minimumPassRate() { return minimum; }

    public static EvalSuiteFile load(Path path) throws IOException {
        JsonNode spec = new ObjectMapper(new YAMLFactory())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(path.toFile());
        if (spec == null || !spec.isObject()) throw new IllegalArgumentException("Expected a YAML mapping");
        Set<String> keys = Set.of("name", "dataset", "k", "minimumPassRate", "exact", "regex",
                "schema", "maxLatencyMillis", "maxOutputTokens", "tools");
        spec.fieldNames().forEachRemaining(key -> {
            if (!keys.contains(key)) throw new IllegalArgumentException("Unknown suite setting " + key);
        });
        String dataset = required(spec, "dataset");
        Path file = path.toAbsolutePath().resolveSibling(dataset).normalize();
        Frame frame;
        if (dataset.endsWith(".jsonl")) frame = JsonLinesFrame.readText(file);
        else if (dataset.endsWith(".parquet")) {
            try {
                frame = ParquetFrame.read(file);
            } catch (NoClassDefFoundError missing) {
                if (!"io/cortexj/data/parquet/ParquetFrame".equals(missing.getMessage())) throw missing;
                throw new IOException("Parquet evaluation requires cortexj-cli-parquet on the classpath. "
                        + "Use the CLI add-on or a JSONL dataset.", missing);
            }
        } else throw new IllegalArgumentException("Expected JSONL or Parquet dataset");
        int k = spec.has("k") ? positive(spec, "k") : 1;
        double minimum = spec.has("minimumPassRate") ? spec.get("minimumPassRate").asDouble(-1) : 1;
        if ((spec.has("minimumPassRate") && !spec.get("minimumPassRate").isNumber())
                || k > 100 || !Double.isFinite(minimum) || minimum < 0 || minimum > 1) {
            throw new IllegalArgumentException("Invalid k or minimumPassRate");
        }
        List<Grader> graders = new ArrayList<>();
        boolean exact = flag(spec, "exact", true);
        boolean tools = flag(spec, "tools", false);
        if (exact) graders.add(new ExactMatchGrader(false));
        if (tools) graders.add(new ToolTrajectoryGrader());
        if (spec.has("regex")) graders.add(new RegexGrader(required(spec, "regex")));
        if (spec.has("schema")) graders.add(JsonValidityGrader.fromSchema(spec.get("schema").toString()));
        if (spec.has("maxLatencyMillis")) graders.add(new LatencyBudgetGrader(positive(spec, "maxLatencyMillis")));
        if (spec.has("maxOutputTokens")) graders.add(new TokenBudgetGrader(positive(spec, "maxOutputTokens")));
        if (graders.isEmpty()) throw new IllegalArgumentException("Suite must declare a grader");
        List<EvalCase> cases = new ArrayList<>();
        int id = frame.schema().indexOf("id");
        int prompt = frame.schema().indexOf("prompt");
        int expected = exact ? frame.schema().indexOf("expected") : -1;
        int trajectory = tools ? frame.schema().indexOf("tools") : -1;
        for (List<String> row : frame.rows()) {
            String answer = exact ? row.get(expected) : "";
            if (answer == null || row.get(prompt) == null || row.get(prompt).isBlank()) {
                throw new IllegalArgumentException("Missing prompt or expected value");
            }
            String names = tools ? row.get(trajectory) : "";
            if (names == null) throw new IllegalArgumentException("Missing tool trajectory");
            cases.add(new EvalCase(row.get(id), row.get(prompt), answer,
                    names.isBlank() ? List.of() : List.of(names.split("\\s*,\\s*", -1)), null));
        }
        return new EvalSuiteFile(new EvalSuite(required(spec, "name"), cases), graders, k, minimum);
    }

    private static boolean flag(JsonNode node, String key, boolean fallback) {
        if (!node.has(key)) return fallback;
        if (!node.get(key).isBoolean()) throw new IllegalArgumentException("Expected boolean " + key);
        return node.get(key).booleanValue();
    }

    private static String required(JsonNode node, String key) {
        String text = node.path(key).textValue();
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return text;
    }

    private static int positive(JsonNode spec, String key) {
        JsonNode value = spec.get(key);
        if (!value.isInt() || value.intValue() <= 0) throw new IllegalArgumentException("Invalid " + key);
        return value.intValue();
    }
}
