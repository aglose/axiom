---
title: Axiom
template: home.html
description: Run fewer JVM tests in Gradle. Explore six Android PR benchmarks, see how Axiom validates merge queue results, and try it alongside your full suite.
---

<section class="hero">
  <div class="wrap">
    <a class="release" href="changelog/"><span>v@VERSION@</span> What’s new <svg class="stroke" viewBox="0 0 24 24" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg></a>
    <h1>Run fewer tests.<br>Ship faster.</h1>
    <p>Axiom records what each JVM test uses, then reruns the tests your change can affect. Use it with Gradle on Kotlin, Java and Android projects. <span>All for free.</span></p>
    <div class="actions">
      <a class="primary" href="quickstart/">Get started <svg class="stroke" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 12h17m-7-7 7 7-7 7"/></svg></a>
      <div class="install">
        <code>brew install aglose/tap/axiom</code>
        <button id="copy" hidden aria-label="Copy install command"><svg class="stroke" viewBox="0 0 24 24" aria-hidden="true"><rect x="8" y="8" width="13" height="13" rx="2"/><path d="M15 5V4a1 1 0 0 0-1-1H5a2 2 0 0 0-2 2v9a1 1 0 0 0 1 1h1"/></svg></button>
        <span role="status"></span>
      </div>
    </div>
  </div>
</section>

<section class="wrap split" id="benchmarks">
  <div>
    <h2 aria-live="polite"><span id="saving">66–86%</span> less <span id="phase">CI</span> time.</h2>
    <p id="context">Six replayed pull requests on Element X Android, with 4,895 recorded tests. Each job includes a cold Gradle start, compilation and export.</p>
    <a class="more" href="benchmarks/#six-merged-pull-requests">Explore the benchmarks</a>
  </div>
  <div class="figure">
    <div class="figure-top">
      <div class="legend"><span>Full suite</span><span>Axiom</span></div>
      <div class="switch" role="group" aria-label="Time comparison" hidden>
        <button aria-pressed="true">Whole job</button>
        <button aria-pressed="false">Select + run</button>
      </div>
    </div>
    <div class="chart" aria-label="Elapsed seconds by pull request" role="group">
      <div><b>332</b><b>72</b><span>PR 1</span></div>
      <div><b>375</b><b>93</b><span>PR 2</span></div>
      <div><b>455</b><b>155</b><span>PR 3</span></div>
      <div><b>495</b><b>157</b><span>PR 4</span></div>
      <div><b>529</b><b>134</b><span>PR 5</span></div>
      <div><b>544</b><b>74</b><span>PR 6</span></div>
    </div>
  </div>
</section>

<section class="wrap block" id="features">
  <h2>From a code change to a test run</h2>
  <div class="features">
    <div>
      <svg class="stroke" viewBox="0 0 32 32" aria-hidden="true"><path d="M6 9v14m0-7h12q7 0 7-7m-7 7q7 0 7 7"/><circle cx="6" cy="6" r="3"/><circle cx="6" cy="26" r="3"/><circle cx="25" cy="6" r="3"/><circle cx="25" cy="26" r="3"/></svg>
      <h3>Trace each test</h3>
      <p>Attach a Gradle init script without editing your build. One full run records methods, files and resources down to individual Android string keys.</p>
      <a class="more" href="how-it-works/">How recording works</a>
    </div>
    <div>
      <svg class="stroke" viewBox="0 0 32 32" aria-hidden="true"><path d="m19 2-15 17h10l-1 11 15-18H18z"/></svg>
      <h3>Run the affected tests</h3>
      <p>Compare the compiled build with the recording. Run selected tests in Gradle, use forked JVMs in CI or keep a warm daemon for local edits.</p>
      <a class="more" href="cli-reference/">Choose a runner</a>
    </div>
    <div>
      <svg class="stroke" viewBox="0 0 32 32" aria-hidden="true"><path d="m16 2 12 5v8q0 10-12 15Q4 25 4 15V7zM10 16l4 4 8-9"/></svg>
      <h3>Check for missed failures</h3>
      <p>Start in shadow mode. Compare decisions with your full Gradle job using <code>axiom verify</code>. Keep a full run on main or nightly to catch missed dependencies.</p>
      <a class="more" href="soundness/">See selection limits</a>
    </div>
  </div>
  <details>
    <summary>Which test frameworks work with Axiom?</summary>
    <p>JUnit 4, JUnit 5 and Robolectric support individual test selection. Axiom selects TestNG, Spock and Kotest by class. Use the Gradle filter for TestNG, HTML reports or coverage. It runs unsupported engines such as jqwik and Cucumber in full.</p>
    <a class="more" href="ci-and-merge-queue/#compatibility-and-rollout">Check compatibility</a>
  </details>
  <details>
    <summary>When does Axiom run extra tests?</summary>
    <p>New tests, earlier failures and tests flagged for untracked inputs run again. Changes to shared code can select most of a suite. For a tiny suite, selection can cost more than it saves.</p>
    <p>Some inputs can escape detection entirely, including external services and state shared between processes. Run those suites in full.</p>
    <a class="more" href="soundness/#2-207-change-audit-on-element-x-android">Read the Android failure audit</a>
  </details>
</section>

<section class="wrap split" id="queue">
  <div>
    <h2>Validate the merge queue.</h2>
    <p>A passing test on one PR can fail when two changes meet. Axiom checks what the test ran against changes from every other queued PR and from main.</p>
    <p>Configure the GitHub Action to verify signed results and compile the merge. It runs the remaining tests, or the full suite if evidence is missing or rejected.</p>
    <a class="more" href="ci-and-merge-queue/#phase-3-merge-queue-checks-axiom-merge-check">Set up merge checks</a>
  </div>
  <div class="example">
    <h3>Can we reuse this result?</h3>
    <p>In PR 1, <code>PriceTest</code> passed using <code>RateTable</code>. What happens when PR 2 joins the queue?</p>
    <div class="switch" role="group" aria-label="Merge queue scenario" hidden>
      <button aria-pressed="true">Unrelated edit</button>
      <button aria-pressed="false">Shared code</button>
      <button aria-pressed="false">Missing proof</button>
    </div>
    <div class="outcome" aria-live="polite">
      <strong>Reuse the result</strong>
      <p>PR 2 edits an unrelated icon. The recorded inputs to PriceTest are unchanged, and its signed result checks out.</p>
    </div>
    <small>Illustration only. The workflow example has been tested with a simulated queue. Keep an unfiltered job required during rollout.</small>
  </div>
</section>

<section class="wrap block" id="comparison">
  <h2>Axiom and Develocity PTS</h2>
  <p>Both tools help you run fewer tests. Axiom is free under the <a href="https://github.com/aglose/axiom/blob/main/LICENSE">Apache 2.0 license</a>. You can use it locally and in CI without buying a license or running a selection server.</p>
  <table>
    <thead>
      <tr><th scope="col">In a Gradle build</th><th scope="col">Axiom</th><th scope="col">Develocity Predictive Test Selection</th></tr>
    </thead>
    <tbody>
      <tr>
        <th scope="row">Cost</th>
        <td>Free for every contributor, including on private projects.</td>
        <td>Develocity lists <a href="https://develocity.ai/pricing/">annual pricing per committer</a> and offers a free trial.</td>
      </tr>
      <tr>
        <th scope="row">Test selection</th>
        <td>One local recording maps inputs to tests. A change to a single method can select individual JUnit tests.</td>
        <td>A <a href="https://develocity.ai/product/predictive-test-selection/">model trained on your build history</a> predicts which test classes are relevant.</td>
      </tr>
      <tr>
        <th scope="row">Result reuse</th>
        <td>In a <a href="#queue">merge queue</a>, Axiom can verify signed PR results and check whether another PR or main changed what a test ran.</td>
        <td>The <a href="https://docs.gradle.com/downloads/gradle-plugin-javadoc/4.4.3/com/gradle/develocity/agent/gradle/test/PredictiveTestSelectionMode.html">remaining tests mode</a> checks prior outcomes for the same inputs. The documented modes don’t describe signed checks across queued PRs.</td>
      </tr>
      <tr>
        <th scope="row">Before rollout</th>
        <td>Run <code>axiom verify</code> alongside your full suite to check for missed failures on incoming changes.</td>
        <td>Use the PTS simulator to evaluate predictions against past builds in Build Scan history.</td>
      </tr>
    </tbody>
  </table>
  <small>Our <a href="#benchmarks">benchmarks</a> compare Axiom with full Gradle runs. We haven’t timed Axiom and Develocity PTS head to head.</small>
</section>

<section class="wrap block" id="roadmap">
  <h2>What’s next for Axiom?</h2>
  <p>Explore plans for a live merge queue pilot, faster Gradle builds and new Greenlight rules for spotting hidden test inputs.</p>
  <a class="primary" href="roadmap/">View roadmap</a>
</section>
