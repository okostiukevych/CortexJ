# ADR-040 — Data promotion review

**Proposed on 2026-12-30.** [#197](https://github.com/okostiukevych/CortexJ/issues/197)
belongs to [#189](https://github.com/okostiukevych/CortexJ/issues/189).
The review starts from [main at 24e3840](https://github.com/okostiukevych/CortexJ/commit/24e3840b0caa863704ad0c28bcac2ca8a6e14f5e).
[ADR-031](ADR-031-graduation-runbook.md) already defines the runbook.
This proposal records the Data decision separately. Data remains incubating
pending CI, maintainer approval, publication and verification.

## Proposed contract

Keep the [adapter boundary](ADR-019-dataset-abstraction-vs-adapters.md).
Freeze the Java signatures of the nine Data artifacts, the materialized
`DataSource`, `Dataset`, `Frame`, `Column` and `Schema` contracts, and the
ordered frame identity below. The [Data guide](../../data/README.md) lists
migration steps and provider-specific limitations. Identical typed logical
frames must agree even when file bytes differ. Callers control SQL ordering,
column order and input schema.

| Finding | Required behavior | Regression evidence |
| --- | --- | --- |
| P0 D1. Records could disappear or change meaning | Preserve all-missing CSV records, quoted empty strings, multiline fields and empty JSON objects. Reject invalid quotes. | `CsvFrameTest`, `JsonLinesFrameTest` |
| P0 D2. Exact decimals could be rounded or read as unscaled integers | Represent JDBC DECIMAL and NUMERIC and Parquet DECIMAL as plain text with scale. Decode signed INT32, INT64, BINARY and FIXED_LEN_BYTE_ARRAY decimals. Reject unsupported annotations. | `JdbcFrameTest`, `ParquetDeterminismTest`, `DuckDbInteropTest` |
| P0 D3. Distinct schemas could share an identity and transforms could lose types | Use frame v2. Retain typed columns for subsets, including empty subsets, shuffles and partitions of a `FrameDataset`. | `FrameTest`, `DatasetTransformsTest` |
| P1 D4. Invalid columns could survive construction and empty projections lost rows | Check name, declared Java type and size in `SimpleFrame` and non-null value types in `SimpleColumn`. Preserve row count through zero-column projections, splits and batches. | `FrameTest` |

### Frame v2

Compute SHA-256 over the following sequence encoded once as UTF-8. Return
64 lowercase hexadecimal digits. Use decimal counts without padding, each
followed by a colon. Text consists of a count of Java UTF-16 code units
followed by the literal text. Reject malformed Unicode.

1. Emit `CortexJ.Frame/v2` followed by one LF.
2. Emit the column count. For each column in order, emit the name and
   `ColType.name()` as two text values.
3. Emit the row count. Traverse `Frame.rows()` in row-major order with
   exactly one cell per column. Emit `-1:` for null and text for all other
   values, including `0:` for the empty string. Add no separators or padding.

The reference vector in [FrameTest](../../data/data-api/src/test/java/io/cortexj/data/FrameTest.java)
uses one STRING column `"k:\n"` and rows containing `null`, `""` and
`"λ\n🍎"` in Java notation. Its digest is
`5ae1ab1fc7765bf6d4b909ea9a99e428fbd5c8885821600f148242d398fe0be7`.
Keep old run records intact. Track the format separately and regenerate
identities from source before comparing runs across versions. This change
affects frame identities only. The generic SHA-256 helper stays unchanged.

## Promotion gates

| ADR-031 gate | Evidence and remaining work |
| --- | --- |
| 1. Public API | No `experimental.*` packages in the Data public surface. `SimpleFrame.emptyRows(int)` is additive. |
| 2. Provider contracts | All eight registered adapter suites passed locally. The common TCK requires exact empty text where tested, with an explicit Tablesaw exception. The [track check](../../.github/scripts/check-tracks.py) also requires all twelve named regressions to pass. Confirm CI before acceptance. |
| 3. Independent release | The nine modules currently use `1.0.4-RC1`. Historical `1.0.0` coordinates are occupied. Under [ADR-030](ADR-030-per-track-versioning.md), propose `data-1.0.4` with parent and BOM `1.0.4-RC5`. Recheck availability before tagging. |
| 4. Binary compatibility | Local japicmp passed against the nine published RC1 JARs. The synthetic Data method removal was detected. After publication verify the new JARs, enable `cortexj.data.baseline=1.0.4` and `cortexj.compat.data.skip=false`, rerun CI and prove removal detection against that baseline. |
| 5. Demo | All four North Star tests and three architecture guards passed locally. Confirm the PR matrix. |
| 6. Documentation | The Data guide describes the changes. After release verification update the README, API tiers, platform page, maturity table and landing page. Cover DuckDB, flat JSONL, one-way Tribuo import and logical identity. Build the site strictly and audit both repositories for stale labels. |
| 7. Decision | This draft requires maintainer approval of the contract, release and messaging in #197. |
| 8. Scope | The report below separates local evidence from the remaining release work. |

## Local verification

- Eleven new cases reproduced D1–D4 on the original main. A twelfth pins
  the new encoding. On JDK 25 the full 97-project clean install passed
  with 1,168 tests passed and 40 skipped. All 49 Data tests ran and passed.
  A JDK 17 clean verify of 31 projects passed with one ONNX test skipped.
- A separate staging directory contained the proposed nine Data modules,
  parent and BOM. SpotBugs passed in all nine modules. The release consumer
  passed with original, mixed and original-again dependencies. Previously
  published version directories remained intact. No artifacts were published.
- An external client compiled once against RC1 on JDK 17 passed eight checks
  on JDK 17, 21 and 25 with staged JARs. It exercised empty records, empty
  projections, typed transforms, exact decimals, cross-reader equivalence
  and invalid declarations. Existing binaries link. Callers that consume
  decimals or compare stored identities must account for the behavior changes above.

## §159 scope report

1. **User problem.** Move an ordered dataset between JVM applications
   without silently losing rows, precision or type information.
2. **Gap.** A file reader or SQL driver alone cannot define a common
   typed identity across adapters or preserve it through transformations.
3. **Minimal solution.** Keep the existing four column types, materialized
   frames, provider TCK and seed-based operations. Add exact text for
   decimals and explicit schema, row and cell boundaries.
4. **Acceptance.** Require the eight TCK suites, D1–D4 regressions, North
   Star demo and consumer checks. Treat Tablesaw missing text and Tribuo
   sparse features as documented provider limitations.
5. **Runtime impact.** No reverse dependency from Runtime. External format
   libraries remain in their adapters. The architecture guards must pass.
6. **Support cost.** Maintain JDK 17, 21 and 25 coverage, JDBC driver
   behavior, Arrow native access and embedded DuckDB. Frame operations
   and fingerprinting require memory proportional to materialized input.
7. **Exit.** Close #197 only after all gates, public artifact verification
   and the documentation audit. Record the result in #189. Streaming
   interfaces and distributed execution are outside this contract.

## Follow-ups

- [#201](https://github.com/okostiukevych/CortexJ/issues/201) owns experiment
  persistence and replay. Preserve historical identifiers when reading old runs.
- [#207](https://github.com/okostiukevych/CortexJ/issues/207) owns accurate
  Lab environment capture. With mixed versions, Lab RC1 can report its build-time
  Data version. Supply explicit versions until runtime detection is verified.
- [#189](https://github.com/okostiukevych/CortexJ/issues/189) tracks the
  remaining promotions. This decision does not change their maturity or versions.
