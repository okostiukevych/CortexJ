# Data contracts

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

Data remains incubating. [ADR-040](../docs/adr/ADR-040-data-promotion.md)
proposes the following behavior for the next release.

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

`DuckDbFrame.arrow` exposes an Arrow C stream within a callback. Consume
batches before the callback returns. Converting to a Frame copies values.
The Arrow path requires native support and may require
`--add-opens=java.base/java.nio=ALL-UNNAMED` on the classpath.
