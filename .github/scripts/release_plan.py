"""Validate the reactor and print a Maven -pl list against an existing Pages checkout.

Read-only. Invoke from the repository root before staging. Only the explicitly
selected groups, parent and BOM may receive new coordinates.
"""
import argparse
from pathlib import Path
import re
import xml.etree.ElementTree as ET

TRACKS = ("data", "experiments", "lab", "train", "tensor", "research", "eval")
GROUPS = ("runtime",) + TRACKS
NS = {"": "http://maven.apache.org/POM/4.0.0"}


def value(node, path):
    return node.findtext(path, namespaces=NS)


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def group(path):
    if path in ("tck/train", "tck/tensor"):
        return path.split("/")[1]
    prefix = path.split("/")[0]
    return prefix if prefix in TRACKS else "runtime"


def version_key(track):
    return "cortexj." + track + ".version"


def reactor():
    parent = ET.parse("pom.xml")
    bom = ET.parse("bom/pom.xml")
    versions = {k: value(parent, "properties/" + version_key(k)) for k in (*GROUPS, "bom")}
    versions["parent"] = value(parent, "version")
    for name, version in versions.items():
        require(version and re.fullmatch(r"[0-9][0-9A-Za-z.+_-]*", version),
                f"Expected an explicit version for {name}, found {version}")
    require(value(bom, "version") == versions["bom"], "BOM version differs from the Lab export default")
    for name in GROUPS:
        require(value(bom, "properties/" + version_key(name)) == versions[name],
                f"BOM version drift for {name}")
    managed = {}
    for dep in bom.findall("dependencyManagement/dependencies/dependency", NS):
        artifact = value(dep, "artifactId")
        require(artifact not in managed, f"Duplicate BOM entry {artifact}")
        managed[artifact] = value(dep, "version")

    modules = {m.text for m in parent.findall(".//module", NS)}
    for track in TRACKS:
        for pom in Path(track).glob("*/pom.xml"):
            require(pom.parent.as_posix() in modules, f"Missing module {pom}")
    models = {}
    for path in sorted(modules - {"bom"}):
        model = ET.parse(Path(path) / "pom.xml")
        artifact = value(model, "artifactId")
        track = group(path)
        require(artifact not in models, f"Duplicate artifact {artifact}")
        require(value(model, "parent/artifactId") == "cortexj-parent"
                and value(model, "parent/version") == versions["parent"], f"Wrong parent in {path}")
        require(value(model, "version") == versions[track], f"Wrong {track} version for {path}")
        if track in TRACKS:
            for prop, binding in [("baseline", f"cortexj.{track}.baseline"),
                                  ("module.skip", f"cortexj.compat.{track}.skip")]:
                require(value(model, "properties/cortexj.compat." + prop) == "${" + binding + "}",
                        f"Missing {binding} binding in {path}")
        if track in TRACKS or artifact in managed:
            require(managed.get(artifact) == "${" + version_key(track) + "}",
                    f"Wrong or missing {track} BOM binding for {artifact}")
        models[artifact] = (track, model)
    require(not managed.keys() - models.keys(), f"Unknown BOM entries {managed.keys() - models.keys()}")
    for artifact, (owner, model) in models.items():
        for dep in model.findall("dependencies/dependency", NS):
            if value(dep, "groupId") != "io.cortexj":
                continue
            target = value(dep, "artifactId")
            require(target in models, f"Missing dependency {target} for {artifact}")
            track = models[target][0]
            binding = value(dep, "version")
            require(binding == "${" + version_key(track) + "}"
                    or (owner == track == "runtime" and binding == "${project.version}"),
                    f"Wrong {track} dependency binding for {artifact} -> {target}")
    return {**{a: (t, versions[t]) for a, (t, _) in models.items()},
            "cortexj-parent": ("parent", versions["parent"]), "cortexj-bom": ("bom", versions["bom"])}


def select(artifacts, repo, groups):
    base = repo / "io/cortexj"
    require((base / "cortexj-parent").is_dir(), f"Missing published repository in {repo}")
    selected = []
    for artifact, (track, version) in artifacts.items():
        path = base / artifact / version
        if track in groups or track in ("parent", "bom"):
            require(not path.exists(), f"Refusing to overwrite {artifact}:{version}")
            selected.append(":" + artifact)
        else:
            for ext in ("pom", "jar"):
                require((path / f"{artifact}-{version}.{ext}").is_file(),
                        f"Unpublished dependency {artifact}:{version} ({ext})")
    return ",".join(selected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("published", type=Path, help="Existing CortexJ-maven checkout")
    parser.add_argument("--only", nargs="+", choices=GROUPS, default=GROUPS)
    args = parser.parse_args()
    print(select(reactor(), args.published, args.only))
