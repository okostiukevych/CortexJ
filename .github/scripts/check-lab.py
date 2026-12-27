"""Require actual Jupyter conformance and lifecycle results on each OS."""
from pathlib import Path
from xml.etree import ElementTree

reports = Path("lab/notebook/target/surefire-reports")
for suite in ("JupyterWireConformanceTest", "JupyterKernelCancellationTest", "JupyterKernelLiveTest"):
    root = ElementTree.parse(reports / f"TEST-io.cortexj.notebook.{suite}.xml").getroot()
    if int(root.attrib["tests"]) == 0 or any(int(root.attrib[k]) for k in ("skipped", "failures", "errors")):
        raise SystemExit(f"Incomplete Lab suite {suite}")
    print(f"{suite} passed")
