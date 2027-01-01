# ADR-030: Per-Track Versioning and Graduation Bump Policy

- **Status:** Accepted (Phase 1 / G0-1, [#190](https://github.com/okostiukevych/CortexJ/issues/190))
- **Date:** 2026-12-08
- **Related:** ADR-016 (Track Boundaries), ADR-017 (Java Baselines per Track), ADR-031 (Graduation Runbook), #189

## Context

At the time of this decision, CortexJ shipped a stable Runtime (`1.0.x`) alongside six incubating platform tracks
(`Data`, `Experiments`, `Lab`, `Tensor/Autograd`, `Train/PEFT`, `Research`). Before this change
all modules inherited the reactor root version (`1.0.3`), which couples track maturity
to Runtime releases.

## Options Considered

1. **CI-friendly `${revision}` + `flatten-maven-plugin` across all 80+ POMs.**
   - Pros: single property edit on release.
   - Cons: `flatten-maven-plugin` rewrites POMs during build, complicates multi-track
     independent release trains, and adds build-plugin surface area to every module.
2. **Per-track version properties in `cortexj-bom` + explicit track `<version>` headers now (Chosen).**
   - Pros: zero build-plugin magic; `cortexj-bom` is already detached from `cortexj-parent`;
     each managed dependency references its track property (`cortexj.data.version`,
     `cortexj.experiments.version`, `cortexj.lab.version`, `cortexj.train.version`,
     `cortexj.tensor.version`, `cortexj.research.version`) independently of the reactor parent version.
   - Cons: bumping a graduated track touches that track's POMs + the matching property in both the parent and the detached BOM.

## Decision

Each of the six tracks starts at its existing Maven coordinate `1.0.3`.
The maintainer chose explicit module versions without flattening. This preserves
existing dependency resolution. These inherited historical numbers do **not**
certify maturity. Each track must pass the gates in ADR-031 independently.
[ADR-035](ADR-035-tensor-autograd-promotion.md) records the first stable
Tensor and Autograd release. [ADR-036](ADR-036-train-peft-promotion.md)
records Train and PEFT 1.0.4. [ADR-039](ADR-039-research-promotion.md)
records Research and NN 1.0.4. [ADR-040](ADR-040-data-promotion.md)
records Data 1.0.4. [ADR-041](ADR-041-experiments-promotion.md) records
Experiments 1.0.4. [ADR-042](ADR-042-lab-notebook-promotion.md) records
Lab and Notebook 1.0.4. Parent and BOM 1.0.4-RC7 select all six tracks at
1.0.4 and keep Runtime and Eval at 1.0.4-RC1.

Parent and BOM 1.0.4 advance Runtime to 1.0.4 and Experiments and Lab to
1.0.5. Data, Tensor, Train and Research retain 1.0.4. Eval retains 1.0.4-RC1.
The [release notes](../../releases/1.0.4/RELEASE_NOTES.md) list the supported scope.

- The published 1.0.3 parent predates track properties. Use a fresh parent
  coordinate whenever those properties change. Every child references that
  parent and has its own literal version. Runtime modules use the same
  explicit Runtime version, independent of parent and BOM.
- Pin `cortexj.runtime.version` and each track version in both the parent
  and detached BOM. Pin `cortexj.bom.version` in the parent for Lab exports.
  A BOM update alone must never advance Runtime dependencies.
- Change the explicit versions of modules in each updated track together.
  Tensor and Train include their respective TCKs under `tck/`. Eval also
  has its own version property. Dependencies between groups always use
  the target group's property. Keep all other track versions unchanged.
- For a track-only release, update the parent references across the reactor
  for builds. Publish only the new parent, BOM and selected modules. Existing
  artifacts retain their original POMs and parent. Never redeploy a coordinate.
- An importing consumer can override the relevant managed dependencies in
  its own dependency management. Importing a BOM does not import its properties.
- Do not overwrite or downgrade a published artifact to give it a graduation
  label. For coordinates already published at 1.0.x choose a fresh higher
  release at promotion and use its actual version for the baseline and tag.
  The campaign's 1.0.0 denotes the first stable contract.

## Graduation Bump Rules & Freeze Protocol

- **During incubating `0.x`:** patch releases preserve contracts, minor releases may evolve public SPIs; breaking
  changes must be noted in PR descriptions and ADR updates.
- **Pre-1.0 Freeze:** once all track TCK & DoD issues are green, no `experimental.*`
  packages remain in public contracts, and a freeze PR removes remaining `@Deprecated`
  scaffolding before tagging `<track>-<version>`.
- **Post-1.0 (`1.x`):** `japicmp` binary compatibility is enforced on every PR in CI;
  breaking changes require a major bump (`2.0.0`) and a new ADR.

## Staging a release

Use JDK 25, Python 3 and a **fresh disposable copy** of the complete CortexJ-maven
checkout. Set `PAGES` to its absolute path. The planner reads its existing
version directories, refuses collisions and checks that all unselected
artifacts exist. It prints the exact Maven reactor selectors. For a single
track append `--only tensor` to the planner command. Omit that option for
a coordinated release where every group has changed.

When Runtime changes, repeat the staging checks in two clean worktrees with
independent Maven caches and Pages copies. In the first, skip the reactor
install and resolve unchanged groups from the published repository. In the
second, run the full install below. Select the same changed groups in both
runs, for example `--only runtime experiments lab`. Compare the embedded
CortexJ versions and SBOMs before publishing.

```sh
set -eu
modules=$(python3 -B .github/scripts/release_plan.py "$PAGES")
mvn -B clean install
python3 -B .github/scripts/check-tracks.py
mvn -B -pl "$modules" deploy -Ppages,sbom -DskipTests -Dcortexj.pages.repo="$PAGES"
# For releases that include the CLI, check both newly shaded JARs.
python3 -B .github/scripts/check-cli.py
python3 -B .github/scripts/test-release.py --staged "$PAGES"
```

The parent runs `.github/scripts/release_pages.py` once during `deploy -Ppages`.
It renders `maven-repo/index.html.in`, copies the static assets and writes
`assets/catalog.js` in `PAGES`. The generator reads the entire validated reactor,
including unchanged tracks. The Maven and Gradle snippets use the BOM version.
The CLI links, release notes and checksums follow Runtime. Track versions
can advance independently.

The parent runs before the remaining modules. Wait for the entire deploy and
`test-release.py --staged` to succeed before publishing. The staged test rejects
a missing or stale page, catalog or asset and checks the selected POMs and JARs.
To check just the page, run
`python3 -B .github/scripts/release_pages.py "$PAGES" --check`.
Commit `index.html`, `assets/` and `.nojekyll` together with the staged Maven
files in CortexJ-maven. Pushing that checkout to `main` publishes the page and
artifacts in the same GitHub Pages deployment. Maven itself never pushes to Git.

For the published-dependency run, omit the full-reactor test report check as well. Avoid
`-am` on the deploy command because it would republish those dependencies.
The file repository keeps historical metadata. Review the diff against the
original checkout, including every old version directory, before publishing.
The consumer test uses an isolated Maven cache and temporarily relabels
the Tensor artifacts to check that a newer Tensor, parent and BOM resolve
alongside unchanged Runtime, Train and Research versions. It then retests
the original BOM. In each scenario it compiles and runs the generated Lab
project using the BOM chosen by the session. The test does not publish anything.
