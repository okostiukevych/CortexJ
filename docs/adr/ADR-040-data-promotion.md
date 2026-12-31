# ADR-040 — Data 1.0.4

**Accepted on 2026-12-31.** [#197](https://github.com/okostiukevych/CortexJ/issues/197)
belongs to [#189](https://github.com/okostiukevych/CortexJ/issues/189).
The review starts from [main at 24e3840](https://github.com/okostiukevych/CortexJ/commit/24e3840b0caa863704ad0c28bcac2ca8a6e14f5e).
[PR #293](https://github.com/okostiukevych/CortexJ/pull/293) addressed D1–D4.
The follow-up review of [31927ea](https://github.com/okostiukevych/CortexJ/commit/31927ea4eb0317c2f066d5ec928da95d265034be)
exposed five further adapter issues, D5–D9.
After [PR #294](https://github.com/okostiukevych/CortexJ/pull/294), the audit of
[255a5fb](https://github.com/okostiukevych/CortexJ/commit/255a5fb65e65b2f1cd2516dd3485e31e86c1e653)
found D10 in mixed-column CSV and JSONL files.
After [PR #297](https://github.com/okostiukevych/CortexJ/pull/297), the audit of
[7085f6d](https://github.com/okostiukevych/CortexJ/commit/7085f6d63dfe6786c2dd6aa701eb8cb9605a27a4)
reproduced D11 and D12 in Arrow IPC files and streams, including on the published RC1.
[ADR-031](ADR-031-graduation-runbook.md) already defines the runbook.
The maintainer approved the contract and release after
[PR #298](https://github.com/okostiukevych/CortexJ/pull/298) fixed both Arrow issues.
The release commit follows [b9f1b89](https://github.com/okostiukevych/CortexJ/commit/b9f1b899449728733067c5fc57d0f1c67e08b5c8).
[Data 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/data-1.0.4)
is the first stable Data release for JDK 17+.

## Accepted contract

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
| P0 D5. Arrow discarded zero-column rows | Count every batch, including empty batches. Preserve the row count and v2 fingerprint across IPC files and streams. Reject counts outside the frame range. | `ArrowFrameTest` |
| P0 D6. Arrow unsigned values could wrap or fail to cast | Widen UInt8, UInt16 and UInt32 to LONG. Decode every UInt64 as unsigned decimal STRING. Agree with DuckDB on a single Parquet fixture with extrema, sign boundaries and nulls. | `DuckDbInteropTest` |
| P0 D7. JDBC lost binary and bit content | Encode BINARY, VARBINARY, LONGVARBINARY and BLOB as lowercase hex. Preserve BIT as digit text, including leading zeroes supplied by the driver. Keep BOOLEAN typed. Distinguish zero bytes, empty bytes and SQL null. | `JdbcFrameTest`, `DuckDbInteropTest` |
| P0 D8. Inferred doubles merged adjacent integers | Prefer LONG for signed integral columns. When inferring DOUBLE in CSV or flat JSONL, retain text if a magnitude reaches 2⁵³. Check both input orders and apply the same safeguard to DuckDB file reads and Arrow callbacks. | `CsvFrameTest`, `JsonLinesFrameTest`, `DuckDbInteropTest` |
| P1 D9. DuckDB invented a JSON column | Represent a sequence of empty objects as one empty tuple per object. Preserve a real field named `json`, including a string containing `{}`. | `DuckDbInteropTest` |
| P0 D10. Recovering a large amount could change an adjacent ID | Restore only the affected DOUBLE columns as text. Preserve the names, positions, types, nulls and values of all other DuckDB columns on materialized reads and Arrow export. | `DuckDbInteropTest` |
| P0 D11. Arrow dictionary indices could replace the logical data | Use the dictionary value type even for zero rows. Resolve each batch against its current dictionary. Preserve nulls and reject invalid indices. | `ArrowEncodingTest` |
| P0 D12. Arrow Float16 values became raw integers | Read the numeric value of each binary16 cell as DOUBLE, including cells in a dictionary. | `ArrowEncodingTest` |

### Adapter boundaries

A typed frame can only reflect values still present after decoding. In D5–D12
the discrepancies arose before fingerprinting. Keep the v2 encoding unchanged.
The 2⁵³ guard is conservative because the rounded double can already equal
the boundary. Smaller fractional inputs retain ordinary double semantics.
The exact decimal contract applies to declared JDBC and Parquet decimal types.

DuckDB file readers use full input sampling. For a risky floating column
or the synthetic JSON map schema, reread the unchanged file through the
CSV or JSONL adapter. These two existing modules are now runtime dependencies
of the DuckDB adapter. Their input rules apply on fallback. Use a regular
local file that stays unchanged until the callback returns. SQL expressions
and casts in caller-provided queries remain under the caller's control.

For D10, the original DuckDB frame determines column order and the types
of unaffected columns. For example, recovering `9007199254740993` in a
column that also contains `0.5` must preserve distinct text IDs `001` and
`1`. Their projected fingerprints remain unchanged. Two datasets that
differ only in those IDs must still have different frame fingerprints.

Match replacement columns by name. Require equal row counts and the same
set of names. Each replacement must be text with matching null positions
and must parse back to the corresponding DuckDB double. Reject a mismatch
with `IOException` before exposing a frame or calling the Arrow consumer.
These checks assume the same immutable input throughout the read.

Native Arrow export checks floating columns in text inputs before exposing
the first batch. A fresh cursor supplies either native batches for safe
values or the complete DuckDB frame for recovery. Allow memory for this
frame, the source reread and the resulting IPC stream. Parquet bypasses
the text checks. The callback borrows the reader for its duration.

Arrow IPC readers use the same conversion for plain vectors and dictionary
values. A null index and an index pointing to a null entry both yield a
missing cell. Validate the index against the dictionary size before
narrowing it to an integer. A missing dictionary or an out-of-range index
fails with `IOException`. The reader owns the vectors. Copy logical values
while their batch is current, so later dictionary replacements cannot
change earlier rows. Writers continue to emit plain vectors.

Float16 values widen to DOUBLE with signed zero, subnormals, infinities
and NaN preserved as numeric values. The original NaN payload and the
physical dictionary layout are outside frame identity. Reimport affected
RC1 data from source before recomputing fingerprints.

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

| ADR-031 gate | Evidence |
| --- | --- |
| 1. Public API | No `experimental.*` packages in the Data public surface. `SimpleFrame.emptyRows(int)` is additive. |
| 2. Provider contracts | All eight registered adapter suites passed locally. The common TCK requires exact empty text where tested, with an explicit Tablesaw exception. The [track check](../../.github/scripts/check-tracks.py) also requires all 37 named regressions to pass. The maintainer confirmed the PR checks. |
| 3. Independent release | Eight artifacts already used `1.0.0`. Under [ADR-030](ADR-030-per-track-versioning.md), all nine use `1.0.4` with parent and BOM `1.0.4-RC5`. Other tracks keep their versions. |
| 4. Binary compatibility | All nine modules passed japicmp against the published RC1 and 1.0.4 JARs. The [removal controls](../../.github/scripts/test-track-compat.sh) check `Fingerprint.sha256Hex(String)` and `ArrowFrame.readStream(InputStream)` against the published baseline. |
| 5. Demo | All four North Star tests and three architecture guards passed locally. The maintainer confirmed the PR matrix. |
| 6. Documentation | The [Data guide](https://okostiukevych.github.io/CortexJ-site/docs/platform/data/), README, API tiers, platform overview, roadmap, compatibility matrix and landing page cover the stable scope. Strict MkDocs and the maturity audit passed. Ten public pages matched the [site build](https://github.com/okostiukevych/CortexJ-site/tree/318c7067339fab7a7b36d074a297cc663eb271a7). |
| 7. Decision | The maintainer approved ADR-040, the release and the documentation scope for #197. |
| 8. Scope | The §159 report records evidence, operating costs and follow-ups. |

## Local verification

- Eleven cases reproduced D1–D4 on the original main. A twelfth pins
  the v2 encoding. Nine more tests failed against 31927ea, including a
  UInt16 cast failure. A tenth verifies that a 5,000-row CSV with ordinary
  doubles still reaches the callback in multiple batches.
- Five D10 tests failed on 255a5fb. Four cover padded IDs in CSV and
  JSONL over JDBC and Arrow. The fifth checks two affected columns,
  case-sensitive text, nulls and ordinary numeric columns. Two additional
  tests cover inconsistent rereads and a large value in row 5,003.
- All eight [Arrow encoding tests](../../data/data-arrow/src/test/java/io/cortexj/data/arrow/ArrowEncodingTest.java)
  failed on 7085f6d. Two dictionaries with the same indices and different
  colours previously produced identical frames. The tests compare each
  decoded frame to plain text, replace a dictionary mid-stream and cover
  nulls, empty batches and invalid indices including 2³². Float16 fixtures
  include signed zero, the smallest positive subnormal, the largest finite
  value, infinities, NaN and a dictionary beside an ordinary integer column.
- On JDK 17, 21 and 25, the independent Arrow reproducer recovered the
  original strings and numeric values in files and streams. A separate
  check compared all 65,536 binary16 patterns across 16 batches with a
  reference computed from the sign, exponent and fraction. It checked
  signed zero and treated all NaNs as equal. Both checks also passed on
  the staged artifacts.
- The [DuckDB integration suite](../../data/data-duckdb/src/test/java/io/cortexj/data/duckdb/DuckDbInteropTest.java)
  exercises actual Parquet, Arrow, SQL, CSV and JSONL inputs. File and
  stream tests in [ArrowFrameTest](../../data/data-arrow/src/test/java/io/cortexj/data/arrow/ArrowFrameTest.java)
  also exercise zero-column batches of sizes 2, 0 and 3. Marking a required
  case skipped in a copy of the reports made the track check fail by name.
- The external D10 reproducer passed on JDK 17, 21 and 25 through both
  paths and both formats. Each run recovered the exact amount and kept
  different fingerprints for `001` and `1`. The earlier D5–D9 audit passed
  twelve additional checks on each JDK. Eleven failed before the D5–D9
  changes.
- JDK 17 clean verify passed across 29 projects with 383 tests passed and
  one ONNX skip.
  The JDK 25 clean install passed all 97 projects with 1,193 tests passed
  and 40 skipped. All 74 Data tests ran without skips on JDK 25 and in
  the staged build. The 35 Data class files in the two builds matched.
- The 49-project compatibility build checked all nine Data modules against
  their published RC1 JARs. The method removal controls detected the
  expected incompatibilities. A client compiled once against RC1 passed
  eight checks without recompilation on JDK 17, 21 and 25 with the staged
  JARs. Existing binaries link. Callers that depend
  on inferred types, Arrow indices or raw Float16 bits, binary or bit
  values, exact decimals or stored frame identities must account for the
  behavior changes described above.
- An isolated staging directory contained the proposed nine Data modules,
  parent and BOM. SpotBugs reported zero findings in all nine modules.
  The 29 JARs, 11 POMs and 10 JSON files passed checksum verification.
  All 7,305 files in the existing version directories remained unchanged.
  The original, mixed-version and original-again consumers passed. A
  separate Maven project that declared only the DuckDB adapter from
  CortexJ resolved both text adapters transitively and exercised both
  fallback paths. This rehearsal used a local file repository.

## Release verification

The [release commit](https://github.com/okostiukevych/CortexJ/commit/15a88877e87568ada49f293ebea43a257250f50a)
passed the full JDK 25 build across 97 projects. Of 1,233 tests, 1,193
passed and 40 were skipped. All 74 Data tests ran. The 35 Data class files
matched the published JAR contents byte for byte.

- [CortexJ Maven](https://github.com/okostiukevych/CortexJ-maven/commit/f5d511a11a8b0668d03046039bf3a68d5e86bca0)
  serves the nine modules and parent and BOM 1.0.4-RC5. The public copies
  of all 183 files matched the publication tree. The [SHA256SUMS](https://github.com/okostiukevych/CortexJ/releases/download/data-1.0.4/SHA256SUMS)
  cover 29 JARs, 11 POMs and ten CycloneDX documents. The distribution
  metadata omits local staging paths.
- A separate Maven application imported the BOM with no CortexJ artifacts
  in its initial cache. All nine modules resolved to 1.0.4. It passed 23
  tests on each of JDK 17 and 25. The CSV guide example produced the same
  ordered frame fingerprint and split on both JDKs.
- The 49-project compatibility build used the published 1.0.4 baseline
  for Data. Removing either guarded method in an isolated copy produced
  `METHOD_REMOVED`. The release and compatibility commits trigger CI on main.

## §159 scope report

1. **User problem.** Move an ordered dataset between JVM applications
   without silently losing rows, precision or type information.
2. **Gap.** A file reader or SQL driver alone cannot define a common
   typed identity across adapters or preserve it through transformations.
3. **Minimal solution.** Keep the existing four column types, materialized
   frames, provider TCK and seed-based operations. Add exact text for
   decimals, binary data, bits and UInt64. Preserve explicit schema, row
   and cell boundaries.
4. **Acceptance.** Require the eight TCK suites, D1–D12 regressions, North
   Star demo and consumer checks. Treat Tablesaw missing text and Tribuo
   sparse features as documented provider limitations.
5. **Runtime impact.** No reverse dependency from Runtime. External format
   libraries remain in their adapters. The architecture guards must pass.
6. **Support cost.** Maintain JDK 17, 21 and 25 coverage, JDBC driver
   behavior, Arrow native access and embedded DuckDB. Frame operations
   and fingerprinting require memory proportional to materialized input.
   Budget for additional text scans and the in-memory fallback described above.
7. **Exit.** The release, public verification and documentation audit
   satisfy the eight gates. #197 and #189 record the outcome. General
   streaming interfaces and distributed execution remain outside this contract.

## Follow-ups

- [#201](https://github.com/okostiukevych/CortexJ/issues/201) owns experiment
  persistence and replay. Preserve historical identifiers when reading old runs.
- [#207](https://github.com/okostiukevych/CortexJ/issues/207) owns accurate
  Lab environment capture. With mixed versions, Lab RC1 can report its build-time
  Data version. Supply explicit versions until runtime detection is verified.
- [#189](https://github.com/okostiukevych/CortexJ/issues/189) tracks the
  remaining promotions. This decision does not change their maturity or versions.
