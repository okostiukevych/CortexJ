# ADR-031: Track Graduation Runbook (0.x to 1.0)

- **Status:** Accepted (Phase 1 / G0-2, [#191](https://github.com/okostiukevych/CortexJ/issues/191))
- **Date:** 2026-12-08
- **Related:** #189, ADR-016, ADR-030, ADR-032

## Honesty Rule

> **A graduation claim may never exceed what automated tests prove.**
> Anything closed partially stays listed as follow-up in the track's promotion ADR
> and never enters the `1.0` contract silently.

## The 8-Point Promotion Gate Checklist (Contract of Record)

Every track promotion issue (`Data-3`, `Experiments-4`, `Lab-6`, `Tensor/Autograd`,
`Train/PEFT`, `Research`) MUST close all eight gates before removing the
`incubating` label:

1. No `experimental.*` packages remain in the track's public contracts
   (promoted or moved; recorded in the API stability documentation).
2. A TCK contract exists for every public SPI of the track and runs against all
   registered providers in CI.
3. The track publishes its own semver `1.0.0` (stops inheriting the reactor root
   version; `bom/pom.xml` per-track property updated per ADR-030).
4. Binary compatibility is enforced per track (`-Pcompat` / `japicmp` baseline):
   any breaking change fails CI without a major bump.
5. A smoke/demo is green in CI for the track.
6. All documentation and site labels are updated (track page, maturity table,
   API stability, `README.md`, landing page).
7. A promotion ADR is published: what is frozen, what remains follow-up — with
   explicit GitHub issue numbers.
8. A scope-gate report confirms no claim exceeds what tests prove.

## Promotion Release Sequence

1. **Verify all track issues & TCK green:** confirm every child issue of the track
   is closed and `ArchitectureGuardTest` (ADR-016) passes.
2. **Version bump:** set the track's modules to `1.0.0` and update
   `cortexj.<track>.version` in `bom/pom.xml`.
3. **Publish `<track>-1.0.0`:** tag `<track>-1.0.0`, deploy artifacts to
   `okostiukevych/CortexJ-maven` (and Central Portal once #240 is active), verify
   HTTP 200 on the published JARs.
4. **Activate `japicmp` baseline:** set `cortexj.<track>.baseline=1.0.0` and
   `cortexj.compat.<track>.skip=false` in `.github/workflows/ci.yml`.
5. **Update docs & site:** update `README.md` and `CortexJ-site` maturity tables,
   track docs, and landing badges; verify `mkdocs build --strict`.
6. **Publish Promotion ADR:** record frozen contracts and follow-up issue numbers.

## Post-Graduation Grep Audit

Run across both `CortexJ` and `CortexJ-site` (excluding historical ADRs/changelogs):

```bash
grep -rn -i 'incubating' README.md site-docs/docs/ index.html
```

**Expected clean state:** zero references labelling the graduated `<track>` as
`incubating` or `0.x`. Historical ADRs and release notes remain untouched.
