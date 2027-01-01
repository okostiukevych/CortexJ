"""Exercise a clean Maven consumer, then an independent Tensor release in a private repo."""
import argparse
from pathlib import Path
from shutil import copyfile, copytree
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

from release_pages import stage
from release_plan import GROUPS, NS, reactor, require, select, value

ET.register_namespace("", NS[""])
ROOT = Path(__file__).resolve().parents[2]


def files(repository, artifact, version):
    directory = repository / "io/cortexj" / artifact / version
    return directory / f"{artifact}-{version}.pom", directory / f"{artifact}-{version}.jar"


def seed(repo, staged):
    # Only the artifacts a remote client would see. Never use an installed
    # io.cortexj artifact from the developer's Maven cache.
    root = ET.parse("pom.xml")
    paths = [Path(".")] + [Path(m.text) for m in root.findall(".//module", NS)]
    for path in paths:
        source = path / "pom.xml"
        model = ET.parse(source)
        name, version = value(model, "artifactId"), value(model, "version")
        pom, jar = files(repo, name, version)
        pom.parent.mkdir(parents=True)
        source_pom, source_jar = (files(staged, name, version) if staged
                                  else (source, path / "target" / jar.name))
        copyfile(source_pom, pom)
        # An unchanged track still references the parent it shipped with.
        # Preserve that parent even when the new BOM selects a later track.
        if staged:
            published = ET.parse(pom)
            parent = value(published, "parent/version")
            if parent and parent != value(root, "version"):
                previous, _ = files(staged, "cortexj-parent", parent)
                cached, _ = files(repo, "cortexj-parent", parent)
                if not cached.exists():
                    cached.parent.mkdir(parents=True, exist_ok=True)
                    copyfile(previous, cached)
        if value(model, "packaging") != "pom":
            require(source_jar.stat().st_size <= 100 * 1024**2, f"Oversized jar {name}")
            copyfile(source_jar, jar)


def update(model, key, number):
    model.find(key, NS).text = number


def promote_tensor(repo, old):
    # Give the three moving parts distinct values so version coupling is visible.
    parent, bom, tensor = "90.0.1-test", "90.0.2-test", "90.0.3-test"
    changes = {"parent": parent, "bom": bom, "tensor": tensor}
    proposed = {key: (track, changes.get(track, version)) for key, (track, version) in old.items()}
    plan = select(proposed, repo, {"tensor"})
    require(":cortexj-tensor-tck" in plan and ":cortexj-api" not in plan,
            "Tensor release incorrectly selects Runtime or omits its TCK")
    for item in plan.split(","):
        artifact = item[1:]
        track, version = proposed[artifact]
        src, binary = files(repo, artifact, old[artifact][1])
        model = ET.parse(src)
        update(model, "version", version)
        if track == "tensor":
            update(model, "parent/version", parent)
        else:
            update(model, "properties/cortexj.tensor.version", tensor)
            if track == "parent":
                update(model, "properties/cortexj.bom.version", bom)
        pom, jar = files(repo, artifact, version)
        pom.parent.mkdir(parents=True)
        model.write(pom, encoding="utf-8", xml_declaration=True)
        if track == "tensor":
            copyfile(binary, jar)
    return proposed


def smoke(repo, versions):
    # Compile the independent wire client and offline model fixture against consumer JARs only.
    project = repo.parent / "consumer"
    if not project.exists():
        copytree(ROOT / ".github/scripts/consumer", project)
        for module, source in (("lab/notebook", "notebook/JupyterConformanceClient.java"),
                               ("worker", "worker/teststub/EchoStubProvider.java")):
            relative = Path("src/test/java/io/cortexj") / source
            (project / relative).parent.mkdir(parents=True, exist_ok=True)
            copyfile(ROOT / module / relative, project / relative)
    cmd = ["mvn", "-B", "-ntp", "-f", str(project / "pom.xml"),
           "-Dmaven.repo.local=" + str(repo), "-Dconsumer.output=" + str(repo.parent / "target")]
    for key, artifact in (("bom", "bom"), ("runtime", "api"), ("train", "train-api"),
                          ("tensor", "tensor-api"), ("research", "research"),
                          ("experiments", "experiments-api"), ("data", "data-api"),
                          ("lab", "lab-api")):
        cmd.append(f"-Dexpected.{key}={versions['cortexj-' + artifact][1]}")
    export = repo.parent / "export"
    subprocess.run(cmd + ["-Dconsumer.export=" + str(export), "clean", "test"], check=True)
    # Resolve the BOM selected by Lab itself. Do not inject expected.bom or
    # use reactor classes to compile the generated client's Runtime API call.
    subprocess.run(["mvn", "-B", "-ntp", "-f", str(export / "pom.xml"),
                    "-Dmaven.repo.local=" + str(repo), "clean", "test"], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staged", type=Path, help="Use a local Maven Pages layout instead of reactor jars")
    args = parser.parse_args()
    current = reactor()
    if args.staged:
        stage(args.staged.resolve(), current, check=True)
    with TemporaryDirectory() as tmp:
        cache = Path(tmp) / "repository"
        seed(cache, args.staged)
        try:
            select(current, cache, GROUPS)
        except SystemExit as error:
            require("Refusing to overwrite" in str(error), str(error))
        else:
            raise SystemExit("Existing Maven coordinates were accepted for re-publication")
        smoke(cache, current)
        mixed = promote_tensor(cache, current)
        smoke(cache, mixed)
        smoke(cache, current)
        print("Original, mixed-version and original-again consumers passed. Existing coordinates protected.")
