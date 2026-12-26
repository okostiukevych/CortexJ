"""Check reactor, detached BOM, compatibility bindings and adapter test results."""
from pathlib import Path
import xml.etree.ElementTree as ET

NS = {"": "http://maven.apache.org/POM/4.0.0"}
TRACKS = ("data", "experiments", "lab", "train", "tensor", "research", "eval")


def value(node, path):
    return node.findtext(path, namespaces=NS)


def require(condition, message):
    if not condition:
        raise SystemExit(message)


root = ET.parse("pom.xml")
bom = ET.parse("bom/pom.xml")
managed = {value(dep, "artifactId"): value(dep, "version")
           for dep in bom.findall("dependencyManagement/dependencies/dependency", NS)}
modules = {node.text for node in root.findall(".//module", NS)}
track_artifacts = {}
for track in TRACKS:
    key = f"cortexj.{track}.version"
    version = value(root, "properties/" + key)
    require(version and version == value(bom, "properties/" + key), f"BOM drift: {track}")
    for pom in Path(track).glob("*/pom.xml"):
        model = ET.parse(pom)
        artifact = value(model, "artifactId")
        track_artifacts[artifact] = key
        require(str(pom.parent) in modules, f"Missing module: {pom}")
        require(value(model, "version") == version, f"Version drift: {pom}")
        require(managed.get(artifact) == "${" + key + "}", f"Missing BOM binding: {artifact}")
        for prop, binding in [("baseline", f"cortexj.{track}.baseline"),
                              ("module.skip", f"cortexj.compat.{track}.skip")]:
            require(value(model, "properties/cortexj.compat." + prop) == "${" + binding + "}",
                    f"Missing {binding} binding: {artifact}")

for module in modules:
    model = ET.parse(Path(module) / "pom.xml")
    for dep in model.findall("dependencies/dependency", NS):
        key = track_artifacts.get(value(dep, "artifactId"))
        if key:
            require(value(dep, "version") == "${" + key + "}", f"Wrong {key} binding in {module}")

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
print(f"Checked {len(track_artifacts)} artifacts and {len(adapters)} adapter suites")
