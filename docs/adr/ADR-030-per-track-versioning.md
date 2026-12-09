# ADR-030: Per-Track Versioning and Graduation Bump Policy

- **Status:** Accepted (Phase 1 / G0-1, [#190](https://github.com/okostiukevych/CortexJ/issues/190))
- **Date:** 2026-12-08
- **Related:** ADR-016 (Track Boundaries), ADR-017 (Java Baselines per Track), ADR-031 (Graduation Runbook), #189

## Context

CortexJ ships a stable Runtime (`1.0.x`) alongside six incubating platform tracks
(`Data`, `Experiments`, `Lab`, `Tensor/Autograd`, `Train/PEFT`, `Research`). Today
all modules inherit the reactor root version (`1.0.3`), which couples track maturity
to Runtime releases.

## Options Considered

1. **CI-friendly `${revision}` + `flatten-maven-plugin` across all 80+ POMs.**
   - Pros: single property edit on release.
   - Cons: `flatten-maven-plugin` rewrites POMs during build, complicates multi-track
     independent release trains, and adds build-plugin surface area to every module.
2. **Per-track version properties in `cortexj-bom` + explicit track `<version>` headers on graduation (Chosen).**
   - Pros: zero build-plugin magic; `cortexj-bom` is already detached from `cortexj-parent`;
     consumers can pin tracks independently via BOM properties (`cortexj.data.version`,
     `cortexj.experiments.version`, `cortexj.lab.version`, `cortexj.train.version`,
     `cortexj.tensor.version`, `cortexj.research.version`) while reactor root stays
     unchanged (`1.0.3` / Runtime line).
   - Cons: bumping a graduated track touches that track's POMs + one property in `bom/pom.xml`.

## Decision

1. `bom/pom.xml` declares explicit per-track version properties:
   - `cortexj.runtime.version`
   - `cortexj.data.version`
   - `cortexj.experiments.version`
   - `cortexj.lab.version`
   - `cortexj.train.version`
   - `cortexj.tensor.version`
   - `cortexj.research.version`
   Defaulting to `${project.version}` until a track promotes on its own clock.
2. When a track graduates, its modules declare `<version>1.0.0</version>` (no longer
   inheriting the Runtime root version), its BOM property flips to `1.0.0`, and its
   per-track `japicmp` baseline (`cortexj.<track>.baseline`) is activated in `-Pcompat`.

## Graduation Bump Rules & Freeze Protocol

- **During incubating `0.x`:** minor/patch changes may evolve public SPIs; breaking
  changes must be noted in PR descriptions and ADR updates.
- **Pre-1.0 Freeze:** once all track TCK & DoD issues are green, no `experimental.*`
  packages remain in public contracts, and a freeze PR removes remaining `@Deprecated`
  scaffolding before tagging `<track>-1.0.0`.
- **Post-1.0 (`1.x`):** `japicmp` binary compatibility is enforced on every PR in CI;
  breaking changes require a major bump (`2.0.0`) and a new ADR.
