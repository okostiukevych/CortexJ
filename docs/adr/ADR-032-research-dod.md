# ADR-032: Definition of Done — CortexJ Research 1.0

- **Status:** Accepted by maintainer (Phase 1 / G0-5, [#194](https://github.com/okostiukevych/CortexJ/issues/194))
- **Date:** 2026-12-08
- **Related:** #189, #225, #226, #227, #232, ADR-016, ADR-028, ADR-031

## Context

The technical specification defines explicit Definitions of Done for Lab (§154),
Train (§155), and Tensor/Autograd (§156), but omitted a Definition of Done for
the **Research** track. Research cannot honestly graduate to `1.0` without one.

The following section mirrors §161 of the internal v3.0 specification.

## §161 Definition of Done — CortexJ Research 1.0

CortexJ Research graduates from `0.x` to `1.0.0` when all ten criteria below are
closed and CI-verified:

1. **Versioned Card Schema:** `ModelCard` / `ExperimentCard` schema carries an
   explicit `schemaVersion` with documented backward-compatibility guarantees.
2. **Stable Card Rendering:** deterministic Markdown and JSON card renderers are
   verified by golden-output tests.
3. **Stable Citation Export:** BibTeX / CSL-JSON citation export is deterministic
   and round-trip validated.
4. **Card Store SPI & TCK:** `CardStore` SPI exists with a TCK contract passing
   against the reference local store in CI (#225).
5. **Demonstrable Benchmark Harness:** an end-to-end benchmark harness demo runs
   green in CI without attributing native backend numbers to the platform (#226).
6. **Research-vs-Runtime Isolation Verified (ADR-028):** automated negative tests
   prove research code execution cannot weaken Runtime repository, native, or
   network trust defaults (#232).
7. **Card ↔ Experiment Provenance Linkage:** every exported card links
   cryptographically (dataset fingerprint + model revision + run ID) to an
   `experiments/` run and supports exportable reproducible experiment bundles (#232).
8. **Stabilized Tensor/Autograd Foundation:** `research/nn` inherits the graduated
   `Tensor/Autograd 1.0` contract (Research graduates strictly after Tensor 1.0).
9. **Strict Track Boundaries (ADR-016):** `ArchitectureGuardTest` confirms zero
   dependency from Runtime core modules onto Research modules.
10. **Docs, Examples & Graduation Gates:** all 8 gates of ADR-031 are closed,
    examples build green in CI, and site/README labels are updated (#227).
