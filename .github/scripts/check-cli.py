"""Test the shaded distribution on a build JDK and optional additional JVMs."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from release_plan import reactor

ROOT = Path(__file__).resolve().parents[2]


expected = reactor()


def artifact(module):
    pom = ET.parse(ROOT / module / "pom.xml")
    name = pom.findtext("{*}artifactId")
    version = pom.findtext("{*}version")
    path = ROOT / module / "target" / f"{name}-{version}.jar"
    size = path.stat().st_size
    if size > 100 * 1024**2:
        raise SystemExit(f"{path.name} exceeds the Pages Git file limit ({size} bytes)")
    with ZipFile(path) as jar:
        if b"multi-release: true" not in jar.read("META-INF/MANIFEST.MF").lower().splitlines():
            raise SystemExit(f"Missing Multi-Release manifest in {path.name}")
        # Check the actual shaded contents, including transitive dependencies
        # brought in by previously published Eval and Train POMs.
        embedded = set()
        for entry in jar.namelist():
            if entry.startswith("META-INF/maven/io.cortexj/") and entry.endswith("/pom.properties"):
                artifact_id = entry.split("/")[-2]
                embedded.add(artifact_id)
                version = expected[artifact_id][1]
                if f"version={version}" not in jar.read(entry).decode().splitlines():
                    raise SystemExit(f"{path.name} contains the wrong {artifact_id}, expected {version}")
        required = {"cortexj-data-api", "cortexj-data-parquet"} if module == "cli/parquet" else {
            "cortexj-api", "cortexj-core", "cortexj-experiments-api", "cortexj-data-api", "cortexj-data-json"}
        if required - embedded:
            raise SystemExit(f"{path.name} missing {sorted(required - embedded)}")
    print(f"{path.name}  {size:,} bytes")
    return str(path)


def run(*command, remote=False, expected=0, contains=None):
    # Ignore developer credentials, persistent settings and remote endpoints.
    env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "TMP", "TEMP") if k in os.environ}
    env.update(HOME=tmp, CORTEXJ_HOME=tmp)
    if remote:
        env["CORTEXJ_REMOTE_BASE_URL"] = "http://localhost:1"
    result = subprocess.run(command, cwd=tmp, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, timeout=120)
    if result.returncode != expected or (contains and contains not in result.stdout):
        raise SystemExit(f"{command} returned {result.returncode}\n{result.stdout}")


cli = artifact("cli")
addon = artifact("cli/parquet")
with tempfile.TemporaryDirectory() as tmp:
    both = os.pathsep.join([cli, addon])
    main = "io.cortexj.cli.CortexJMain"
    for java in sys.argv[1:] or ["java"]:
        for remote in (False, True):
            run(java, "-Duser.home=" + tmp, "-jar", cli, "doctor", remote=remote)
        # The add-on includes Hadoop's multi-release DNS provider.
        run(java, "-Duser.home=" + tmp, "-cp", both, main, "doctor", remote=True)
        print(f"doctor passed with and without provider and with Parquet on {java}")
    for fmt in ("jsonl", "parquet"):
        Path(tmp, fmt + ".yaml").write_text(f"name: example\ndataset: rows.{fmt}\n")
    Path(tmp, "rows.jsonl").write_text('{"id":"001","prompt":"2+2","expected":"4"}\n')
    run("javac", "-proc:none", "--release", "17", "-cp", both, "-d", tmp,
        str(ROOT / ".github/scripts/PackagedEval.java"))
    run("java", "-cp", cli + os.pathsep + tmp, "PackagedEval", "jsonl")
    run("java", "-jar", cli, "eval", "parquet.yaml", "--model", "unused", "--offline",
        expected=2, contains="cortexj-cli-parquet")
    run("java", "-cp", both + os.pathsep + tmp, "PackagedEval", "parquet")
    print("JSONL, missing add-on diagnostic and Parquet round trip passed")
