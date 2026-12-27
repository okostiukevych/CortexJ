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

1. Public track contracts contain no `experimental.*` packages (promoted or
   moved; recorded in the API-stability doc).
2. A TCK contract exists for every public SPI of the track and runs against all
   registered providers in CI.
3. The track publishes its own semver `1.0.0` (does not inherit the reactor
   root version).
4. japicmp `-Pcompat` runs for the track with baseline `1.0.0`; binary-breaking
   changes fail CI without a major bump.
5. A smoke/demo is green in CI for the track.
6. Documentation updated: track docs page, platform maturity table,
   API-stability tiers, README, landing-page labels.
7. A promotion ADR is published (what is frozen, what remains follow-up with
   issue numbers).
8. Scope-gate report per spec §159: claimed exit criteria met; no claim
   exceeds what tests prove (honesty policy of §156/§160).

## Promotion Release Sequence

The track owner prepares the evidence and the release maintainer approves and
runs the release. Work on one track at a time. Keep maturity labels unchanged
until the tag and published artifacts have been verified.

1. Check the track DoD, all SPI contracts, the demo, scope report and
   `ArchitectureGuardTest`. Freeze public APIs. Resolve or explicitly defer
   remaining work in the promotion issue.
2. Set fresh versions for the parent, detached BOM and selected track,
   including its TCK where applicable. Follow the [staging procedure](ADR-030-per-track-versioning.md#staging-a-release)
   to check the published repository, build the selected coordinates and
   verify a clean consumer. Keep all other group versions unchanged.
   Use a version higher than any historical shared release.
3. Prepare the matching japicmp baseline in the promotion PR. Run
   `bash .github/scripts/test-track-compat.sh` after the compat build to prove
   that a method removal fails. Do not enable a URL before its JAR exists.
4. Tag `<track>-<version>`, publish the new parent POM, track artifacts and BOM,
   then verify the POMs and JARs in CortexJ-maven. Enable protection in the root POM by setting
   `cortexj.<track>.baseline` to that version and
   `cortexj.compat.<track>.skip` to `false`. The JDK 25 compat job selects
   every track module. Re-run CI against the published baseline. Each other
   incubating track stays at `none` and `true`.
5. Update track docs, README, API stability tiers, site maturity table and
   landing page. Build the site with `mkdocs build --strict`.
6. Publish the promotion ADR with frozen surfaces, evidence and numbered
   follow-ups. Record the audit below in the umbrella and promotion issues.

## Post-Graduation Grep Audit

From the directory containing both checkouts, inspect matches and nearby lines
for the graduated track, including table rows, badges and alternative names.

```bash
for repo in CortexJ CortexJ-site; do
  git -C "$repo" grep -in -C 2 -E 'incubating|0[.]x' -- . \
    ':!docs/adr/**' ':!**/CHANGELOG*' ':!CHANGELOG*' ':!**/releases/**' ':!**/history/**'
done
```

Expect zero current references labelling the promoted track incubating or 0.x.
Keep historical notes and the labels of other incubating tracks intact.
