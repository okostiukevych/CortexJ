"""Require successful Surefire cases in the module that owns each contract."""
from pathlib import Path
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


def require_experiments():
    api = "experiments/experiments-api"
    local = "experiments/experiments-local"
    require(api, "ExperimentRecordTest", "recordKeepsEverythingItCaptured")
    require(api, "ExperimentFailureTest", "legacyAbortNeverCommitsAfterCaptureFailure")
    require(local, "LocalExperimentStoreContractTest",
            "capturesParametersMetricsArtifactsAndProvenance", "unknownIdReturnsNull",
            "autoCaptureProducesDeterministicRerunDescriptor", "errorsDoNotPublishAnActiveRun",
            "retentionPolicyPrunesOldestRunsSafely", "legacyManifestWithoutSchemaVersionDefaultsToV1",
            "retentionProtectsActivePinnedAndForeignFiles", "unknownMetadataAndVersionsNeverTriggerDeletion",
            "priorSchemaRestoresParametersSeedsAndHardware", "lockedRunsMatchAfterExcludingRunTimeAndHardware",
            "cleanupRefusesUntrackedArtifactsAndIgnoresLinks")
    require(local, "LocalExperimentStoreTest", "guardDecisionsSurviveReloadWithoutContent",
            "doubleRunCapturesIdenticalProvenance", "artifactsAreCopiedNeverMoved")
    require(local, "ExperimentIntegrityTest", "legacyRetentionRefusesEntireBatchBeforeDeletion",
            "sameNameCopiesKeepDistinctBytesAndDigests", "readsAndDeletionRejectChangedMissingExtraOrRenamedCopies",
            "failedWriteAbortAndFailedCommitCannotPublish")
    require(local, "ExperimentReplayTest", "replayRequiresCompleteImmutableInputsAndUnambiguousSeed",
            "replayRejectsMissingOrContradictoryProvenance", "lockValidationHappensBeforeStaging",
            "legacyTrainingIdentityIsNeverInferredFromTheRun", "namedSeedsSurviveReplayAcrossBothSchemas",
            "conflictingSeedSourcesRefuseReplay")
    require(local, "ExperimentLockTest", "differentPinnedFilesRemainDistinctWithoutDigests",
            "unresolvedPlanAndLegacySelectedVersionCannotBeCaptured",
            "modelShaRequiresExactly64HexDigitsBeforeStaging",
            "replayRevalidatesHistoricalLockFieldsWithoutRewritingThem")
    require("planner", "LockfileTest", "selectedRuntimeVersionSurvivesLockfileRoundTrip",
            "lockfileNeverRelabelsAnotherChecksumAsSha256")
    require("planner", "ConversionPlanningTest", "levelCPlanSelectsConversionWhenNoDirectArtifactExists")
    require("train/train-experiments", "ExperimentTrainingListenerTest", "replayRejectsContradictoryTrainingInputs",
            "replayBindsTheActualTrainingModel", "completionWithoutManifestRemainsObservationOnly")
    require("examples/north-star", "NorthStarDemoTest", "storedRunsMatchBothTrainingPaths")
