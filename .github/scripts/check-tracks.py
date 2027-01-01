"""Check reactor, detached BOM, compatibility bindings and adapter test results."""
from pathlib import Path
import xml.etree.ElementTree as ET

from contract_reports import require_experiments
from release_plan import TRACKS, reactor, require

artifacts = reactor()
lab_pom = ET.parse("lab/lab-api/pom.xml")
lab_deps = {dep.findtext("{*}artifactId") for dep in lab_pom.findall("{*}dependencies/{*}dependency")
            if dep.findtext("{*}scope") != "test" and dep.findtext("{*}groupId") == "io.cortexj"}
require(lab_deps == {"cortexj-api", "cortexj-data-api", "cortexj-experiments-api"},
        "Lab must depend only on public CortexJ APIs (ADR-016)")
require_experiments()
track_count = sum(track in TRACKS for track, version in artifacts.values())

# Surefire discovers tests per module. A service added to a new module
# without a JUnit entry point must not silently pass the reactor.
service = "src/test/resources/META-INF/services/io.cortexj.data.tck.DataSourceContract$Adapter"
adapters = {path.parents[5] for path in Path("data").glob("*/" + service)}
required = {Path("data/data-" + name) for name in
            ("csv", "parquet", "json", "duckdb", "arrow", "tablesaw", "tribuo", "jdbc")}
require(required <= adapters, "Missing reference adapter")
for adapter in adapters:
    reports = (adapter / "target/surefire-reports").glob("TEST-*.xml")
    require(any(case.get("name", "").startswith("registeredAdapters(") and
                case.find("skipped") is None and case.find("failure") is None and case.find("error") is None
                for report in reports for case in ET.parse(report).iter("testcase")),
            f"Registered adapter suite did not run in {adapter}")

# #197 covers loss of rows, decimal precision and schema identity outside the common TCK.
regressions = {
    "FrameTest": {"mismatchedColumnsFailBeforeBatching", "emptyProjectionKeepsRowsThroughHeadBatchesAndSplit",
                  "schemaBoundariesAreUnambiguousEvenWithoutRows", "frameV2MatchesReferenceEncoding"},
    "DatasetTransformsTest": {"allRowTransformsRetainSchemaIncludingEmptySubsets"},
    "ArrowFrameTest": {"zeroColumnProjectionSurvivesFileAndStream", "countsEmptyTuplesAcrossBatches"},
    "ArrowEncodingTest": {"dictionaryFilePreservesLogicalIdentity", "dictionaryStreamPreservesLogicalIdentity",
                          "replacementDictionaryAppliesOnlyToLaterBatches", "emptyDictionaryBatchKeepsValueType",
                          "invalidIndicesFailBeforeNarrowing", "halfPrecisionFilePreservesValues",
                          "halfPrecisionStreamPreservesValues", "dictionaryHalfPrecisionUsesValuesAlongsidePlainColumns"},
    "CsvFrameTest": {"quotedEmptyAndMissingRecordsSurvive", "rejectBrokenQuotesWithRecordNumber",
                     "inferencePreservesIntegersBeyondExactDoubleRange"},
    "JsonLinesFrameTest": {"emptyObjectsKeepTheirPositions", "inferencePreservesIntegersBeyondExactDoubleRange"},
    "JdbcFrameTest": {"decimalAndNumericKeepScalePrecisionAndNulls", "binaryAndBlobUseContentIncludingEmptyAndNull"},
    "ParquetDeterminismTest": {"decimalUsesDeclaredScaleForEveryPhysicalEncoding",
                               "unsupportedLogicalTypesNeverBecomeRawIntegers"},
    "DuckDbInteropTest": {"decimalColumnsMatchAcrossNativeAndParquetReaders", "unsignedArrowMatchesDuckDbAtEveryWidth",
                          "blobAndBitPreserveContentsAndLeadingZeros", "emptyObjectsDoNotInventAJsonColumn",
                          "nativeTextReadersKeepLargeIntegersInMixedColumns",
                          "ordinaryFloatingPointCsvStillUsesNativeBatches",
                          "csvFallbackPreservesNeighbouringIds", "csvArrowFallbackPreservesNeighbouringIds",
                          "jsonFallbackPreservesNeighbouringIds", "jsonArrowFallbackPreservesNeighbouringIds",
                          "fallbackOnlyChangesUnsafeColumns", "fallbackChecksColumnNamesRowCountAndValues",
                          "lateLargeIntegerKeepsEarlierIdsAndNulls"},
}
for suite, methods in regressions.items():
    passed = {case.get("name", "").split("(")[0]
              for report in Path("data").glob(f"*/target/surefire-reports/TEST-io.cortexj.data.*{suite}.xml")
              for case in ET.parse(report).iter("testcase")
              if case.get("classname", "").split(".")[-1] == suite
              and all(case.find(tag) is None for tag in ("failure", "error", "skipped"))}
    require(methods <= passed, f"Missing successful {suite} regressions: {sorted(methods - passed)}")
print(f"Checked {track_count} artifacts, {len(adapters)} adapter suites and "
      f"{sum(map(len, regressions.values()))} Data regressions")
