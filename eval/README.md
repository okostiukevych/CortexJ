# Evaluation (incubating)

Use JDK 17 or later and a text generation model. Save this as `suite.yaml`.

```yaml
name: arithmetic
dataset: cases.jsonl
k: 2
minimumPassRate: 1.0
exact: true
```

Place `cases.jsonl` next to the suite.

```json
{"id":"sum","prompt":"Reply with only the result of 2+2","expected":"4"}
```

```sh
cortexj eval suite.yaml --model "$MODEL"
cortexj eval suite.yaml --model "$CANDIDATE" --baseline "$RUN_ID"
```

The dataset can also be a local Parquet file with the same columns.
The standard CLI includes JSONL. To use Parquet, put the companion JAR from
the same build on the classpath. Build both from the repository root with
JDK 25. The following example uses the source candidate version.

```sh
mvn -B -pl cli,cli/parquet -am clean package -DskipTests
version=1.0.4-RC1
java -cp "cli/target/cortexj-cli-$version.jar:cli/parquet/target/cortexj-cli-parquet-$version.jar" \
  io.cortexj.cli.CortexJMain eval suite.yaml --model "$MODEL"
```

On Windows, use a semicolon between the JAR paths. The library dependency
`cortexj-eval-runner` retains Parquet support. Only the CLI distribution
separates Hadoop and its native codecs.

Use unique ids. Exact matching is enabled by default and requires `expected`.
Other YAML settings include `regex`, `schema` (a JSON Schema object),
`maxLatencyMillis`, `maxOutputTokens` and `tools` (compare the ordered,
comma-separated names in the tools column). Set `exact: false` to use only
other graders. The programmatic `LlmJudgeGrader` accepts a separate text
generation capability. Its live test requires `CORTEXJ_EVAL_JUDGE_MODEL`.

A case passes when any of k attempts (1–100) passes every grader. The best
passing attempt wins, then highest score. Baselines require the same suite,
ordered case ids, expected answers, tool expectations, metadata, k and grading
configuration. Prompts and model revisions may change. The full dataset
fingerprint still includes the prompts. Exit 1 signals a rate below the
threshold, a newly failing case or a drop in mean score or pass rate.
Invalid input, incompatible baselines and execution errors return 2.
Success returns 0.

Use the printed run id for subsequent comparisons. The default store is
`~/.cortexj/experiments`. Set `--store` to choose another directory.
The experiment owns JSON and Markdown reports with scores and latency.
Raw model responses are omitted from those reports. See
[provenance and retention](../docs/adr/ADR-033-provenance-v2.md).
