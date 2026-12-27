"""Require executed contracts on the JDKs that include each track."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def require(module, suite, *methods):
    reports = Path(module, "target", "surefire-reports")
    passed = {case.get("name", "").split("(")[0]
              for report in reports.glob("TEST-*." + suite + ".xml")
              for case in ET.parse(report).iter("testcase")
              if all(case.find(tag) is None for tag in ("failure", "error", "skipped"))}
    missing = set(methods) - passed
    if missing:
        raise SystemExit(f"{module}/{suite} missing successful tests: {sorted(missing)}")


require("train/train-api", "TrainingContractsAndResumeTest",
        "trainCheckpointResumeIsBitExactDeterminism", "rejectsTruncatedOversizedAndNonfiniteState",
        "plannerTracksTensorPayloadAndChecksBudgetBeforeDispatch", "mixedPrecisionNegotiationIsExplicitNeverSilent")
shared = ("backendIdIsNonBlankAndStable", "evaluateReportsHonestSupportAndReason",
          "rejectsUnsupportedBeforeDispatch")
require("train/train-djl", "DjlTrainingBackendContractTest", *shared)
require("train/train-remote", "RemoteTrainingBackendContractTest", *shared, "remoteFitAndResume")
require("train/train-experiments", "ExperimentTrainingListenerTest", "metricsStreamIntoTheExperiment")
require("train/train-peft", "AlignmentAlgorithmsTest", "alignmentRewardImprovesAcrossCheckpoint",
        "clippedGradientAndKlMatchCentralDifferences", "dpoLossAndGradientsMatchFiniteDifferenceAndImproveMargin")
require("examples/north-star", "NorthStarDemoTest", "endToEndChainIsDeterministic")
if int(sys.argv[1]) >= 21:
    require("research/research", "ResearchWorkflowTest", "benchmarkCaptureAndPortableReplay",
            "isolationCannotChangeRuntimeDefaults", "bothCardTypesPreserveLinksAndAuthors",
            "tensorCodecReadsTrainingState", "rejectsUnknownSchemaAndUnsafeMarkup")
    require("research/research", "ResearchTrackContractTest",
            "bibtexMarkdownAndExperimentBundleExportVerifyAndTamperDetection")
print("Training and applicable Research contracts passed")
