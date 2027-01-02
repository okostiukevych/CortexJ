"""Require executed contracts on the JDKs that include each track."""
import os
import sys
from contract_reports import require, require_experiments


require_experiments()
require("runtimes/llamacpp", "LlamaServerBridgeTest",
        "rawPromptOptInPreservesTextAndSharesNeitherChatTemplateNorState")
require("train/train-peft", "LoRASafetensorsInteropTest",
        "pytorchFactorsMergeAndReexportWithoutRenaming", "nonFiniteFactorsCannotReachTheMergedModel",
        "foreignNamingFailsTyped", "offsetsBeyondFileSizeFailTyped")
require("converters/lora", "LoraMergeTest", "mergeAppliesAdapterExactly", "shapeMismatchFailsTyped")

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
require("train/train-experiments", "ExperimentTrainingListenerTest", "metricsStreamIntoTheExperiment",
        "failedSecondProjectionPreservesFirstMetric")
require("train/train-experiments", "LiveTrainingMetricsLifecycleTest",
        "indexedStepsAreMonotonicAndCompletionDetaches",
        "cancellationDropsPendingAndLateCallbacksBeforeReattachment", "rejectsInvalidDisplayOptions")
require("train/train-peft", "AlignmentAlgorithmsTest", "alignmentRewardImprovesAcrossCheckpoint",
        "clippedGradientAndKlMatchCentralDifferences", "dpoLossAndGradientsMatchFiniteDifferenceAndImproveMargin")
require("train/train-djl", "BackendLlmGatesTest", "invalidOptionsFailBeforeWeightLoading")
require("train/train-peft", "LoRAAdapterTest", "configurationRoundTripsAndRejectsTampering")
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
print("Experiments, Training and applicable Research contracts passed")
