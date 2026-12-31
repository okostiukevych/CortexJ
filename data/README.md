# Data 1.0.4 on Java 17+

[Data 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/data-1.0.4)
is stable for the materialized Java API, eight adapters, seeded transforms
and ordered frame identity. [ADR-040](../docs/adr/ADR-040-data-promotion.md)
defines the contract. General streaming interfaces and distributed execution
remain outside this release.

## Install

Use [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/) with
`io.cortexj:cortexj-bom:1.0.4-RC6`. Select the adapters you need. For
example, `io.cortexj:cortexj-data-csv:1.0.4` includes the API transitively.
See the [Maven configuration and runnable example](https://okostiukevych.github.io/CortexJ-site/docs/platform/data/).
The [release checksums](https://github.com/okostiukevych/CortexJ/releases/download/data-1.0.4/SHA256SUMS)
use paths relative to the Maven repository.

## Comparing frames

A frame fingerprint covers the typed schema and ordered logical rows.
Match column names, types, order and row order across readers. SQL callers
should request a stable ordering. Source paths and file encoding are outside
this identity. Explicit schemas are useful for empty exports and for values
such as identifiers with leading zeroes.

A missing cell is null. CSV distinguishes bare empty fields from quoted empty
strings. Flat JSONL uses JSON null. JDBC and Arrow preserve nulls. Parquet
uses absent optional values. Tablesaw uses its missing-value representation
for empty text. Tribuo preserves absent sparse features as missing and
rejects numeric NaN where it cannot be represented. Literal text `NaN` and
numeric zero are data. Choose a lossless format when empty text and missing
values must be distinct. The TCK exercises CSV, JSONL, JDBC, Parquet, Arrow,
Tablesaw, Tribuo and DuckDB.

## Upgrading from Data 1.0.4-RC1

The nine artifacts retain binary compatibility with RC1. Recheck stored
data and inferred types when upgrading.

- A blank record in single-column CSV contributes one missing cell.
  A quoted empty string requires a text column during inference. A final
  line terminator alone adds no row. Invalid quoting fails with the logical
  record number. Every JSONL object counts, including `{}`.
- `SimpleFrame.emptyRows(n)` represents `n` rows with no columns.
  Selecting zero columns preserves the row count. Use `String`, `Long`,
  `Double` and `Boolean` for their corresponding schema types. Construction
  rejects inconsistent column declarations and mistyped `SimpleColumn` values.
- JDBC `DECIMAL` and `NUMERIC` and Parquet `DECIMAL` now produce `STRING`.
  Read them as plain decimal text and use `new BigDecimal(text)` for arithmetic.
  Preserve trailing zeroes when comparing frames. Unsupported Parquet logical
  types, raw binary, INT96, nested and repeated fields fail on read.
- JDBC `BINARY`, `VARBINARY`, `LONGVARBINARY` and `BLOB` produce lowercase
  hex text, including two digits per byte and an empty string for zero bytes.
  Decode with `HexFormat.of().parseHex(text)`. JDBC `BIT` produces a string
  of zeroes and ones. Driver spellings `true` and `false` map to `1` and
  `0`. A driver must preserve the bit string for leading zeroes to survive.
  Other bit spellings fail with `SQLException`. `BOOLEAN` stays boolean.
- Arrow IPC files and streams preserve rows with zero fields. Arrow unsigned
  integers up to 32 bits become `LONG`. UInt64 always becomes unsigned
  decimal text, even when every value fits in a signed long.
- Arrow dictionary columns use the decoded values and their logical type,
  including in empty batches. A null index or a null dictionary entry
  produces a missing cell. Invalid indices raise `IOException`. A stream
  can replace its dictionary between batches. Earlier rows keep their
  original values. Writing a frame produces plain vectors.
- Arrow Float16, Float32 and Float64 map to `DOUBLE`. Float16 values
  such as `1.0` and `-2.0` now read as numbers. Previously those two
  values appeared as `15360.0` and `-16384.0`. Reimport affected Arrow
  files and streams from the original source before comparing results.
- CSV and flat JSONL infer `LONG` when all present tokens fit in a signed
  long. If a column would otherwise become `DOUBLE` and a magnitude reaches
  2⁵³, the whole column stays text. This preserves adjacent large integers
  when a fractional value occurs before or after them. For example, `0.5`
  and `9007199254740993` remain distinct text tokens. Smaller floating
  values still use ordinary double precision.
- Row filters, shuffles, samples and splits of a `FrameDataset` retain the
  typed schema even when the result is empty. Windows contain lists of rows.

**Recompute frame fingerprints before comparing old and new runs.**
The v2 encoding changes every frame digest. Both versions have 64 hex digits.
Record the algorithm alongside each digest, keep historical records intact
and rebuild comparisons from the original ordered data and schema. An old
digest alone cannot be converted. Generic `Fingerprint.sha256Hex` is unchanged.

## Reproducibility and memory

`DatasetTransforms` returns snapshots. The same ordered input and seed
reproduce a shuffle, sample without replacement and split. Three-way splits
round the train and validation sizes separately, cap validation at the
remaining rows and give the remainder to test. Stratified splits round per
group. Filter preserves order. Use `Frame.select` for projection, `batches`
for chunks and `window` for sliding windows.

Close `FilesystemCorpusDataSource.lines()` with try-with-resources even on
early termination. Sequential reading holds a sorted path list and reads
one file at a time. Memory grows with file count and line length.
`read()` materializes the full dataset. See [adapter scope](../docs/adr/ADR-019-dataset-abstraction-vs-adapters.md).

## DuckDB

Add `cortexj-data-duckdb` for the embedded JDBC engine. `DuckDbFrame.source`
defers a CSV, JSONL or Parquet read until `read()`. It then materializes a
frame. File readers allow only the selected local file. Default in-memory
connections disable external access and extension autoload and lock settings.
Use trusted SQL and bind values. Keep untrusted queries in an isolated process.
See [DuckDB security guidance](https://duckdb.org/docs/stable/operations_manual/securing_duckdb/overview).

DuckDB inspects the complete CSV or JSONL input for type inference. Keep
the input file unchanged for the duration of a read. An all-empty JSONL
object sequence has zero columns. A real field named `json` is preserved.
For that empty schema or a potentially lossy floating column at or above
2⁵³ in magnitude, the adapter rereads the file with the Data CSV or JSONL
reader. Use comma-separated UTF-8 CSV or flat UTF-8 JSONL for this path.
Both readers are transitive dependencies of `cortexj-data-duckdb`.

Only affected floating columns switch to text. For example, a payment
column containing `9007199254740993` and `0.5` becomes text. If DuckDB
read a separate ID column as text, `001` and `1` remain distinct. This
applies to both materialized reads and Arrow callbacks. The adapter keeps
the original column order and checks row count, names, null positions and
the numeric interpretation of replacement values. A mismatch fails with
`IOException`. It cannot recover text that DuckDB already converted in a
different column during the original inference.

`DuckDbFrame.arrow` normally exports native Arrow C batches. Text files
with inferred double columns require a range check before the first batch
and a second scan for native export. Exact recovery needs the DuckDB
frame, a second reading of the source and a materialized IPC stream.
Budget memory for these copies. The empty-schema path also materializes
a frame and an IPC stream. Parquet uses native
export directly. Consume batches within the callback. Converting to a
frame copies values.
The Arrow path requires native support and may require
`--add-opens=java.base/java.nio=ALL-UNNAMED` on the classpath.
