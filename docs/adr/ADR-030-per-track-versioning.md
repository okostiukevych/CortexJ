# ADR-030: Per-Track Versioning and Graduation Bump Policy

- **Status:** Accepted (Phase 1 / G0-1, [#190](https://github.com/okostiukevych/CortexJ/issues/190))
- **Date:** 2026-12-08
- **Related:** ADR-016 (Track Boundaries), ADR-017 (Java Baselines per Track), ADR-031 (Graduation Runbook), #189

## Context

CortexJ ships a stable Runtime (`1.0.x`) alongside six incubating platform tracks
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
     `cortexj.tensor.version`, `cortexj.research.version`) while reactor root stays
     unchanged (`1.0.3` / Runtime line).
   - Cons: bumping a graduated track touches that track's POMs + the matching property in both the parent and the detached BOM.

## Decision

Each of the six tracks starts at its existing Maven coordinate `1.0.3`.
The maintainer chose explicit module versions without flattening. This preserves
existing dependency resolution. These inherited historical numbers do **not**
certify maturity. All six tracks remain incubating until the gates in ADR-031 pass.

- Keep the Runtime parent at `1.0.3`. Runtime dependencies of track modules use
  `${project.parent.version}`. A Runtime-only release updates the parent
  references but leaves the track module versions alone. Do not republish
  unchanged track coordinates.
- For a track release, update its explicit module versions and the matching
  `cortexj.<track>.version` in both parent and detached BOM. Use that property
  for all dependencies on that track, including in examples, bridges and CLI.
  Tracks are `data`, `experiments`, `lab`, `train`, `tensor` and `research`.
  Publish a new BOM version when the managed set changes.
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
  scaffolding before tagging `<track>-1.0.0`.
- **Post-1.0 (`1.x`):** `japicmp` binary compatibility is enforced on every PR in CI;
  breaking changes require a major bump (`2.0.0`) and a new ADR.
