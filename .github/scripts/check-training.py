"""Require executed contracts on the JDKs that include each track."""
from pathlib import Path
import os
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


if "--live" in sys.argv or "--release" in sys.argv:
    require("train/train-djl", "DjlTrainingBackendContractTest", "liveCpuAdapterResume")
    require("train/train-djl", "LmTrainingLoopTest",
            "gradientResetClearsExistingNativeViews", "frozenDecoderCanEvaluateButCannotTrainOrCheckpoint")
    require("train/train-djl", "BackendLlmLiveTest", "trainRunsEndToEndOnTheMiniModelAndResumes")
    require("train/train-djl", "DjlLiveTrainingTest", "liveLoraRunProducesDeployableAdapter")
    if "--release" in sys.argv:
        require("train/train-djl-models", "DjlHfTokenizerTest", "realTokenizerEncodesWhenPresent")
        require("train/train-djl", "ParityLaneTest", "greedyContinuationsAgreeWithTheReferenceRuntime")
        require("train/train-djl", "EndToEndLiveTest", "trainedAdapterChangesTheMergedModelBehaviour")

require("train/train-api", "TrainingContractsAndResumeTest",
        "decoderReplayValidatesValuesAndLineage", "nativePlanCannotSilentlyReplaceAdamWOrPolicies",
        "trainCheckpointResumeIsBitExactDeterminism", "rejectsTruncatedOversizedAndNonfiniteState",
        "plannerTracksTensorPayloadAndChecksBudgetBeforeDispatch", "mixedPrecisionNegotiationIsExplicitNeverSilent")
shared = ("backendIdIsNonBlankAndStable", "evaluateReportsHonestSupportAndReason",
          "rejectsUnsupportedBeforeDispatch")
require("train/train-djl", "DjlTrainingBackendContractTest", *shared)
require("train/train-remote", "RemoteTrainingBackendContractTest", *shared, "remoteFitAndResume")
require("train/train-experiments", "ExperimentTrainingListenerTest", "metricsStreamIntoTheExperiment")
require("train/train-peft", "AlignmentAlgorithmsTest", "alignmentRewardImprovesAcrossCheckpoint",
        "clippedGradientAndKlMatchCentralDifferences", "dpoLossAndGradientsMatchFiniteDifferenceAndImproveMargin")
require("train/train-djl", "BackendLlmGatesTest", "invalidOptionsFailBeforeWeightLoading")
require("train/train-peft", "LoRAAdapterTest", "configurationRoundTripsAndRejectsTampering")
require("train/train-experiments", "ExperimentTrainingListenerTest", "failedSecondProjectionPreservesFirstMetric")
require("examples/north-star", "ResumedDeploymentTest", "resumedArtifactDrivesRuntime")
require("examples/north-star", "NorthStarDemoTest", "endToEndChainIsDeterministic")
if int(sys.argv[1]) >= 21:
    require("research/research", "ResearchWorkflowTest", "benchmarkCaptureAndPortableReplay",
            "isolationCannotChangeRuntimeDefaults", "bothCardTypesPreserveLinksAndAuthors",
            "tensorCodecReadsTrainingState", "rejectsUnknownSchemaAndUnsafeMarkup",
            "caseSensitiveIdsInAllNamespaces", "legacyIntegrityDoesNotEstablishAttribution",
            "invalidModelIdPreservesExistingCard", "nullCardPreservesAllNamespaces")
    require("research/research", "CardSchemaTest", "stableWireAndMarkdown",
            "rejectsCoercionAndInvalidMetadata", "migrationKeepsExactLegacySpelling")
    require("research/research", "CitationContractTest", "citationsRoundTrip")
    if os.environ.get("CORTEXJ_WORKER_IMAGE"):
        require("research/research", "ResearchWorkflowTest", "workersPreserveFreshRuntimeDefaults")
    require("research/research", "ResearchTrackContractTest",
            "bibtexMarkdownAndExperimentBundleExportVerifyAndTamperDetection")
print("Training and applicable Research contracts passed")
