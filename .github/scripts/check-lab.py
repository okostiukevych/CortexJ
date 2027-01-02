"""Require actual Jupyter conformance and lifecycle results on each OS."""
from pathlib import Path
from xml.etree import ElementTree

for module, package, suites in (
    ("lab-api", "lab", ("FrameChartsTest", "MavenDependenciesTest")),
    ("notebook", "notebook", ("JupyterWireConformanceTest", "JupyterKernelCancellationTest",
                              "JupyterKernelLiveTest", "LiveTrainingMetricsTest", "NotebookRegressionTest", "WireMessageTest")),
    ("lab-api", "lab", ("LabSessionTest", "ChartRendererAndExportTest", "LabRegressionTest", "CellStreamsTest")),
):
    reports = Path("lab", module, "target/surefire-reports")
    for suite in suites:
        root = ElementTree.parse(reports / f"TEST-io.cortexj.{package}.{suite}.xml").getroot()
        if int(root.attrib["tests"]) == 0 or any(int(root.attrib[k]) for k in ("skipped", "failures", "errors")):
            raise SystemExit(f"Incomplete Lab suite {suite}")
        print(f"{suite} passed")
