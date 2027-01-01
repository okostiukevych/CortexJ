"""Render the Maven landing page into the local Pages checkout during deploy."""
import argparse
import json
from pathlib import Path
from string import Template

from release_plan import reactor, require

SOURCE = Path(__file__).resolve().parents[2] / "maven-repo"


def render(artifacts):
    tracks = {}
    for artifact, (track, version) in sorted(artifacts.items()):
        require(artifact.startswith("cortexj-"), f"Unexpected artifact id: {artifact}")
        record = tracks.setdefault(track, {"version": version, "modules": []})
        require(record["version"] == version, f"Inconsistent versions for {track}")
        record["modules"].append(artifact[len("cortexj-"):])

    versions = {name: group["version"] for name, group in tracks.items()}
    template = Template((SOURCE / "index.html.in").read_text(encoding="utf-8"))
    catalog = "// Release coordinates from release_plan.reactor()\n"
    catalog += "const catalog = " + json.dumps(tracks, indent=2) + ";\n"
    files = {".nojekyll": b"", "assets/catalog.js": catalog.encode()}
    for path in (SOURCE / "assets").iterdir():
        if path.suffix in {".css", ".js", ".woff2", ".png", ".webp", ".txt"}:
            name = "assets/" + path.name
            require(name not in files, f"Cannot shadow generated {name}")
            files[name] = path.read_bytes()
    files["index.html"] = template.substitute(versions).encode()
    return files


def stage(destination, artifacts, check=False):
    require(destination.is_absolute(), "Use an absolute path for cortexj.pages.repo")
    require(not (destination / "assets").is_symlink(), "Unexpected symlink in Pages assets")
    for name, content in render(artifacts).items():
        path = destination / name
        require(not path.is_symlink(), f"Unexpected symlink at {path}")
        if check:
            require(path.is_file() and path.read_bytes() == content,
                    f"Missing or stale Maven page file: {name}")
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--check", action="store_true", help="Compare without modifying the checkout")
    args = parser.parse_args()
    stage(args.destination, reactor(), args.check)
