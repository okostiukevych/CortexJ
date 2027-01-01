"""Exercise the real deploy hook and independent version changes without publishing."""
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

from release_pages import stage
from release_plan import reactor


class PagesTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory(prefix="cortexj-pages-")
        self.addCleanup(tmp.cleanup)
        self.pages = Path(tmp.name).resolve()
        self.current = reactor()

    def catalog(self):
        script = (self.pages / "assets/catalog.js").read_text(encoding="utf-8")
        tracks = json.loads(script.split("const catalog = ", 1)[1].strip().rstrip(";"))
        return {"cortexj-" + name: (track, info["version"])
                for track, info in tracks.items() for name in info["modules"]}

    def test_pages_deploy(self):
        # The directory starts empty. Neither the default target nor a previous
        # checkout can hide a missing Maven execution or a wrong output path.
        subprocess.run(["mvn", "-B", "-ntp", "-pl", ":cortexj-parent,:cortexj-bom,:cortexj-api",
                        "-Ppages", "-DskipTests", "-Dcortexj.pages.repo=" + str(self.pages),
                        "deploy"], check=True)
        stage(self.pages, self.current, check=True)
        self.assertEqual(self.catalog(), self.current)
        for name, ext in [("bom", "pom"), ("api", "jar")]:
            artifact = "cortexj-" + name
            version = self.current[artifact][1]
            self.assertTrue((self.pages / "io/cortexj" / artifact / version /
                             f"{artifact}-{version}.{ext}").is_file())

    def test_independent_versions_and_stale_checkout(self):
        historical = self.pages / "io/cortexj/old/1/old-1.jar"
        historical.parent.mkdir(parents=True)
        historical.write_bytes(b"preserve published files")
        stage(self.pages, self.current)
        versions = {track: f"91.0.{n}" for n, track in
                    enumerate(sorted({track for track, _ in self.current.values()}))}
        changed = {name: (track, versions[track]) for name, (track, _) in self.current.items()}
        changed["cortexj-test-new"] = ("lab", versions["lab"])
        with self.assertRaisesRegex(SystemExit, "stale"):
            stage(self.pages, changed, check=True)
        self.assertEqual(self.catalog(), self.current)
        stage(self.pages, changed)
        self.assertEqual(self.catalog(), changed)
        page = (self.pages / "index.html").read_text(encoding="utf-8")
        runtime, bom = versions["runtime"], versions["bom"]
        for text in (f"releases/tag/{runtime}", f"releases/download/{runtime}/SHA256SUMS",
                     f"cortexj-bom/{bom}/cortexj-bom-{bom}.pom", f"&lt;version&gt;{bom}&lt;/version&gt;",
                     f"java -jar cortexj-cli-{runtime}.jar doctor", f"catalog.js?v={bom}"):
            self.assertIn(text, page)
        for name in ("cli", "cli-parquet"):
            self.assertIn(f"cortexj-{name}/{runtime}/cortexj-{name}-{runtime}.jar", page)
        for track in ("lab", "experiments", "data", "train", "tensor", "research", "eval"):
            self.assertIn(versions[track], page)
        # Advance only Lab, the parent and BOM. Runtime downloads stay unchanged.
        mixed = dict(changed)
        for key, (track, version) in changed.items():
            if track in ("parent", "bom", "lab"):
                mixed[key] = (track, version + "-next")
        stage(self.pages, mixed)
        self.assertEqual(self.catalog(), mixed)
        page = (self.pages / "index.html").read_text(encoding="utf-8")
        self.assertIn("releases/tag/lab-" + versions["lab"] + "-next", page)
        self.assertIn(f"cortexj-bom/{bom}-next/cortexj-bom-{bom}-next.pom", page)
        self.assertIn(f"cortexj-cli-{runtime}.jar doctor", page)
        self.assertEqual(historical.read_bytes(), b"preserve published files")
        (self.pages / "index.html").write_text("old page", encoding="utf-8")
        with self.assertRaisesRegex(SystemExit, "index.html"):
            stage(self.pages, mixed, check=True)


if __name__ == "__main__":
    unittest.main()
