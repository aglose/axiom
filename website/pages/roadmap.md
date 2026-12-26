---
title: Roadmap
description: Proposed Axiom pilots and Greenlight rules, with correctness and performance checks for each.
---

# Roadmap

Our first priority is to find out when a passing result still counts after several pull requests merge. Next, we want to cut the Gradle work that remains even when very few tests run. These are proposals, with no promised release dates.

## Axiom

### Next up · Validate a live merge queue

[Signed results](ci-and-merge-queue.md#signed-pull-request-results) work across CI runners. The queue example has only run against a simulation. Keep a full Gradle job required while piloting the action with compilation enabled.

| Change in the queue | Expected decision |
|---|---|
| Another PR edits an unrelated file | Reuse an eligible signed pass whose recorded inputs still match. |
| A peer PR or main changes a method the test called | Run the affected test on the merge. |
| A Kotlin constant gets inlined across two PRs | Check the compiled merge for changes that the PR recordings alone cannot show. |
| The signed result is missing, stale or for a different suite | Run the full suite. |

Collect the first 100 PRs in [shadow mode](ci-and-merge-queue.md#decide-with-a-scorecard). Track reused results, full runs, elapsed time and new failures against the full job. Investigate every disagreement. An incomplete run cannot count as a match.

### Next up · Spend less time compiling

In [six Android replays](benchmarks.md#six-merged-pull-requests), compilation, export and other overhead took 488 of the remaining 685 seconds. Compare full preparation with the existing opt-in module planner on each suite. Start with leaf edits, then change shared APIs, generated sources and build logic. Require equivalent test inventories and failure detection before expanding the set of validated suites. Fall back to full preparation on uncertainty.

### Later · Explain expensive reruns

Add a report that groups always-run tests by cause and shows how many distinct tests each cause affects. Begin with the existing `axiom snapshot --unsealed-out` report. Include the capture revision and method descriptor so overloaded methods can be distinguished. Keep this work outside the selection path.

## Greenlight proposals

[Greenlight](https://github.com/aglose/greenlight) checks Kotlin and Android source. The ideas below are opt-in diagnostics. **A Greenlight finding, a clean scan or a suppression must never authorize Axiom to skip a test.**

### First experiment · Show the cost of a hidden input

Import Axiom’s report on demand. If several tests call `Config.load()` and it reads an environment variable, show one finding on that method with the number of affected tests. Suggest passing the setting into the test. Stream the rows, verify the revision and map only unambiguous declarations. Count unresolved sites separately. A normal scan should never open the report.

### Candidate rules

| Proposed check | Example and safeguards | How to keep it fast |
|---|---|---|
| Wall clock in a test assertion | Flag a direct read such as `assertEquals(0L, expiry - System.currentTimeMillis())` in a JUnit test. Suggest a fixed clock. Exclude injected clocks, timing benchmarks and unresolved names. | Inspect only assertion arguments in test methods. Resolve the receiver only after a call name matches. |
| Hot flow created per call | A getter returns `events.stateIn(viewModelScope, …)` on each access. Recommend sharing a stable instance. Skip factories, cached values, caller-owned scopes and unknown types. | Filter by `stateIn` or `shareIn` before consulting existing type information. |
| Layer-specific imports | Extend the existing `ForbiddenImport` check with named source layers. For example, disallow Compose UI imports in a domain package while permitting them in UI code. Specify exceptions per layer and test aliases and wildcard imports. | Compile path and package filters once. Inspect import headers in the existing pass without building a dependency graph. |

Start with positive and negative fixtures for each rule, including aliased imports, shadowed names and missing classpaths. Review findings on a public Android checkout before recommending a rule. Avoid automatic edits where intent is ambiguous.

## What a speed improvement must preserve

- **Axiom** — Pair at least 20 runs of the same commits on the same machine. Record median and p95 wall time, CPU time, peak memory, fallbacks and missed failures. Reject a faster median if the tail slows down or a failing test disappears.
- **Greenlight** — Compare the current release with each proposed change, both disabled and enabled. Exercise cold, full, changed-file and no-type scans with one worker and the default worker count. Run the [existing performance checks](https://github.com/aglose/greenlight/tree/main/bench/synth) and the [Android replay](benchmarks.md#greenlight-on-the-full-checkout). Investigate any repeatable time or peak memory increase before enabling a rule.
- **Output** — With the feature off, require identical diagnostics. With it on, only reviewed new findings may differ. Compare sorted results across worker counts. Avoid a second parse or a JVM startup.

See the [original reliability plan and latency goals](https://github.com/aglose/axiom/blob/main/docs/ROADMAP.md) for past experiments, including the ones we dropped.
