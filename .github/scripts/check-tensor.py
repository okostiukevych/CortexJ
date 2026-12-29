"""A successful Maven build must have exercised the Java 21+ tensor contracts."""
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


shared = ("sameDeviceTransfersHaveIndependentLifetimes", "numpyFixtures", "broadcastValuesAndShapes",
          "invalidShapesAndNormalization",
          "memoryLifecycleAndLeakContract", "nestedViewsShareStorageAndCloseIndependently",
          "lifecycleStress2000TensorsAndViews", "stateDictRoundTrip")
require("tensor/tensor-cpu", "CpuBackendContractTest", *shared,
        "closesEarlierTensorsIfBackendRejectsSecondEntry", "closedHandlesReleaseTheirBackingArray")
require("tensor/tensor-vector", "VectorBackendContractTest", *shared, "readsCpuCheckpoint")
require("tensor/tensor-api", "StateDictCodecTest", "v1HeaderAndTruncatedPayloads",
        "deterministicOrderAndFailedSavePreservesExistingFile")
require("tensor/autograd", "AutogradNnOpsGradientSuiteTest",
        "sigmoidTanhGeluReluGradientsMatchFiniteDifference",
        "softmaxLogSoftmaxAndLayerNormGradientsMatchFiniteDifference",
        "matmulTransposeReshapeAndBroadcastGradientsMatchFiniteDifference")
require("tensor/autograd", "AutogradMutationTest",
        "scalarLeafAccumulatesAndFiresHooks", "staleBranchFailsBeforeAnyGradientOrHookChanges",
        "sharedStorageAndDetachedAliasesInvalidateSavedValues", "constantsOutputsAndCheckpointInputsAreGuarded",
        "restoredValuesAndWritesThroughTransferStillInvalidateTheOriginalPass",
        "externallyOwnedArraysUseSnapshotValidation",
        "implicitCheckpointTracksExternalInputsWithoutRetainingItsInternalGraph")
require("tensor/tensor-vector", "TensorConformanceTest", "unwrapIsDocumentedEscapeHatch")
require("research/nn", "StateAndShapeTest", "failedRestorePreservesTreeAndGradients",
        "bothLayoutsValidateBeforeSlicing", "invalidNumbersCannotPoisonState",
        "sharedTensorCannotOverwriteDistinctParameters", "nestedAliasesFailBeforeAnyWrite",
        "untrackedArraysCannotHideSharedStorage")
require("research/nn", "LinearGradientContractTest", "scheduledLinearAndBothShardLayoutsMatchNumpy")
require("examples/java21", "TwoLayerMlpDemoTest", "deterministicTrainingAndExactRestore")
print("CPU, Vector, gradients, checkpoints and MLP verified")
