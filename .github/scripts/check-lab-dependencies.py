"""Build the actual exported notebook with a fresh Maven cache, then replay offline."""
from pathlib import Path
from shutil import which
from subprocess import PIPE, STDOUT, run
from tempfile import TemporaryDirectory

target = Path("lab/lab-api/target").resolve()
fixture = (target / "lab-test-repository").as_uri()
pom = target / "export-dependencies/pom.xml"
installed = (Path.home() / ".m2/repository").as_uri()
with TemporaryDirectory() as folder:
    root = Path(folder)
    settings = root / "settings.xml"
    settings.write_text(f"""<settings>
      <profiles><profile><id>lab</id>
        <repositories>
          <repository><id>fixture</id><url>{fixture}</url></repository>
          <repository><id>reactor</id><url>{installed}</url>
            <releases><checksumPolicy>ignore</checksumPolicy></releases></repository>
        </repositories>
        <pluginRepositories><pluginRepository><id>reactor</id><url>{installed}</url>
          <releases><checksumPolicy>ignore</checksumPolicy></releases></pluginRepository></pluginRepositories>
      </profile></profiles>
      <activeProfiles><activeProfile>lab</activeProfile></activeProfiles>
    </settings>""", encoding="utf-8")
    cache = root / "repo"
    cmd = [which("mvn"), "-B", "-ntp", "-s", str(settings), "-f", str(pom),
           f"-Dmaven.repo.local={cache}"]
    run(cmd + ["clean", "test"], check=True)
    run(cmd + ["-o", "clean", "test"], check=True)
    (cache / "fixture/cortexj/lab/base/1/base-1.jar").write_bytes(b"changed")
    changed = run(cmd + ["-o", "validate"], stdout=PIPE, stderr=STDOUT)
    if changed.returncode == 0 or b"Locked JAR mismatch: fixture.cortexj.lab:base:1" not in changed.stdout:
        raise SystemExit("Expected a locked JAR mismatch during validation.\n"
                         + changed.stdout.decode("utf-8", errors="replace")[-2500:])
    print("Standalone export passed, replayed offline and rejected a modified JAR")
