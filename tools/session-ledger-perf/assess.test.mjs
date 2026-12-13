import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { assessWindow, baselineComparison, baselineLadder, campaign, pairedResult, scenarioLatency } from "./assess.mjs";
import { report } from "./report.mjs";
import { assessRecoveries } from "./recovery-assessment.mjs";

const pools = ["auth", "iam", "member", "security"];
const mysqlNodes = ["db1", "db2", "db3"];

function client(kind, durationSeconds, runId = "candidate", startsAtMs = 1_000_000, version = "B", rate = 20) {
  const baseline = kind === "baseline";
  const browserPlanned = rate * durationSeconds;
  const login = Math.floor(browserPlanned * 0.02);
  const switches = baseline ? 0 : Math.floor(browserPlanned * 0.01);
  return {
    fullWindow: true, runId, phase: "measure", startsAtMs, seed: 7, version, scenario: kind,
    windowSeconds: durationSeconds, browserPlanned, browserGoodputPerSecond: rate,
    operations: {
      "browser/all": { samples: browserPlanned, failures: 0 },
      "platform/profile": { samples: Math.floor(browserPlanned * 0.10) },
      "browser/profile": { samples: browserPlanned - login * 2 - switches, p95ms: 20 },
      "browser/login": { samples: login, p95ms: 125 },
      "browser/logout": { samples: login, p95ms: 30 },
      "browser/switch": { samples: switches },
      "auth/all": { samples: 1000, failures: 0 },
    },
    switchSamplesMs: Array.from({ length: switches }, () => 400),
  };
}

function observed(load, gateway, refresh, { cpu = 0.7, pool = 35 } = {}) {
  return {
    runId: load.runId, phase: load.phase, startsAtMs: load.startsAtMs, windowSeconds: load.windowSeconds,
    environmentSha256: "a".repeat(64), expectedGatewayQps: gateway, mysqlNodes, pools,
    arrivals: Array.from({ length: load.windowSeconds }, (_, offsetSeconds) => ({ offsetSeconds, gateway, refresh })),
    resources: Array.from({ length: load.windowSeconds / 5 + 1 }, (_, i) => ({
      offsetSeconds: i * 5,
      mysql: Object.fromEntries(mysqlNodes.map((name) => [name, { vcpus: 2, cpuSeconds: i * 5 * 2 * cpu }])),
      pools: Object.fromEntries(pools.map((name) => [name, { active: pool, maximum: 50 }])),
    })),
    authority: Array.from({ length: 1100 }, (_, i) => ({
      endpoint: "/inner/session-authority/access", caller: i % 2 ? "gateway" : "iam",
      startedAtMs: load.startsAtMs + i, elapsedMs: 15,
    })),
  };
}

test("target arrival and resources are independently checked against the P02 budgets", () => {
  const run = client("peak", 1800, "peak", 1_000_000, "B", 80);
  run.artifact = { cryptoProtocol: "h2", crypto: "b".repeat(64) };
  run.keysetRefresh = { "tenant/RSA_AES256GCM/1": { samples: 7, p95ms: 8 } };
  run.operations["browser/all"].failures = 3;
  const sample = observed(run, 100, 5);
  assert.equal(assessWindow("peak", run, null).checks.traffic.status, "pending");
  const pass = assessWindow("peak", run, sample);
  assert.equal(pass.cryptoProtocol, "h2");
  assert.equal(pass.cryptoSha256, run.artifact.crypto);
  assert.deepEqual(pass.keysetRefresh, run.keysetRefresh);
  assert.equal(pass.checks.traffic.status, "pass");
  assert.equal(pass.checks.resource.status, "pass");
  assert.equal(pass.latency.authority.all.status, "pass");
  assert.equal(pass.latency.switch.status, "pass");

  const highPool = observed(run, 100, 5, { pool: 36 });
  assert.equal(assessWindow("peak", run, highPool).checks.resource.status, "fail");
  const highCpu = observed(run, 100, 5, { cpu: 0.71 });
  assert.equal(assessWindow("peak", run, highCpu).checks.resource.status, "fail");
  sample.arrivals[60].gateway = 0;
  sample.arrivals[61].gateway = 0;
  sample.arrivals[62].gateway = 0;
  sample.arrivals[63].gateway = 0;
  assert.equal(assessWindow("peak", run, sample).checks.traffic.status, "fail");
  sample.arrivals.pop();
  assert.equal(assessWindow("peak", run, sample).checks.traffic.status, "pending");
  sample.resources.splice(1, 1);
  assert.equal(assessWindow("peak", run, sample).checks.resource.status, "pending");
  sample.startsAtMs += 1;
  assert.equal(assessWindow("peak", run, sample).checks.target.status, "pending");
});

test("complete minute windows span boundary-aligned arrival and CPU samples", () => {
  const run = client("peak", 1800, "rolling-minute", 1_000_000, "B", 80);
  const sample = observed(run, 100, 5, { cpu: 0.5 });
  for (const second of [57, 58, 59, 60, 61, 62]) sample.arrivals[second].gateway = 0;
  for (const row of sample.resources) {
    const extra = Math.max(0, Math.min(row.offsetSeconds - 40, 40));
    row.mysql.db2.cpuSeconds += extra;
  }
  const checked = assessWindow("peak", run, sample);
  assert.equal(checked.checks.traffic.status, "fail");
  assert.equal(checked.checks.traffic.minutes.find(({ offsetSeconds }) => offsetSeconds === 0).inBudget, true);
  assert.equal(checked.checks.traffic.minutes.find(({ offsetSeconds }) => offsetSeconds === 60).inBudget, true);
  assert.equal(checked.checks.resource.status, "fail");
  assert.ok(checked.checks.resource.cpuPeak.db2 > 0.8);
});

test("burst percentiles merge raw same-phase observations, preserving an observed failed stage", () => {
  const windows = Object.fromEntries([0, 1, 2].map((i) => {
    const run = client("burst", 240, `pulse-${i}`, 1_000_000 + i * 400_000, "B", 160);
    const sample = observed(run, 200, 10, { cpu: 0.2 });
    return [i, assessWindow("burst", run, sample)];
  }));
  assert.equal(windows[0].latency.switch.status, "pending");
  assert.equal(scenarioLatency("burst", windows).switch.samples, 1152);
  assert.equal(scenarioLatency("burst", windows).status, "pass");
  const run = client("burst", 240, "slow", 1_000_000, "B", 160);
  const sample = observed(run, 200, 10);
  sample.authority.forEach((value, i) => { if (i < 12) value.elapsedMs = 100; });
  windows[0] = assessWindow("burst", run, sample);
  assert.equal(scenarioLatency("burst", windows).authority.all.status, "pass");
  assert.equal(scenarioLatency("burst", windows).status, "fail");
  delete windows[1];
  assert.equal(scenarioLatency("burst", windows).status, "pending");
});

const symmetricCalibration = { gatewayPerOperation: { A: 1.25, B: 1.25 } };

function baselineFixture(calibration, endpoints) {
  const def = { order: "AB", A: [], B: [] };
  const loads = {};
  const windows = {};
  for (const [slot, version] of ["A", "B"].entries()) {
    const { through, fails = false } = endpoints[version];
    const ladder = baselineLadder(calibration).filter((step) => step.gatewayQps <= through);
    for (const [index, step] of ladder.entries()) {
      const runId = version + "_" + step.gatewayQps;
      const run = client("baseline", 300, runId, 1_000_000 + slot * 8_000_000 + index * 400_000,
        version, step.operationsPerSecond);
      if (fails && step.gatewayQps === through) run.operations["browser/profile"].p95ms = 350;
      def[version].push(runId);
      loads[runId] = run;
      const target = observed(run, Math.round(step.expectedGatewayQps[version]), 0);
      windows[runId] = assessWindow("baseline", run, target);
    }
  }
  return { def, windows, loads };
}

test("paired throughput requires matching environment, bracketed capacity and separate ordered rounds", () => {
  const calibration = { ...symmetricCalibration, extraGatewayQps: [95, 105] };
  const { def, windows, loads } = baselineFixture(calibration, { A: { through: 105, fails: true }, B: { through: 100, fails: true } });
  const compare = () => baselineComparison(def, windows, calibration);
  const first = { order: "AB", ...compare() };
  assert.equal(first.status, "pass");
  assert.equal(first.ratio, 76 / 80);
  assert.deepEqual(first.ratioBounds, { minimum: 76 / 84, maximum: 1 });
  const second = { ...first, order: "BA" };
  assert.equal(pairedResult([first, second]), "pending");
  second.startsAtMs = first.endsAtMs;
  second.endsAtMs += 1_000_000;
  assert.equal(pairedResult([first, second]), "pending");
  second.runIds = ["new-3", "old-3"];
  assert.equal(pairedResult([first, second]), "pass");
  const stopped = { ...loads.B_100, fullWindow: false, completeAttempt: true, stopReason: "error_budget",
    endedAtMs: loads.B_100.startsAtMs + 65_200 };
  const partial = observed(stopped, 100, 0);
  partial.arrivals.length = 65;
  windows.B_100 = assessWindow("baseline", stopped, partial);
  assert.equal(windows.B_100.checks.earlyErrorStop.status, "fail");
  assert.equal(compare().status, "pass");
  partial.arrivals.pop();
  windows.B_100 = assessWindow("baseline", stopped, partial);
  assert.equal(compare().status, "pending");
  partial.arrivals.push({ offsetSeconds: 64, gateway: 100, refresh: 0 });
  const guarded = { ...stopped, stopReason: "resource_limit", resourceGuard: {
    triggerPhase: stopped.phase, triggerAtMs: stopped.startsAtMs + 65_000, observedAtMs: stopped.endedAtMs,
  } };
  partial.resourceStop = { runId: guarded.runId, phase: guarded.phase, reason: "resource_limit",
    family: "pool", source: "auth", firstSampleAtMs: guarded.startsAtMs + 35_000,
    throughSampleAtMs: guarded.resourceGuard.triggerAtMs };
  for (const row of partial.resources.filter(({ offsetSeconds }) => offsetSeconds >= 35 && offsetSeconds <= 65)) {
    row.pools.auth.active = 45;
  }
  windows.B_100 = assessWindow("baseline", guarded, partial);
  assert.equal(windows.B_100.checks.earlyResourceStop.status, "fail");
  assert.equal(compare().status, "pass");
  partial.resources[10].pools.auth.active = 44;
  windows.B_100 = assessWindow("baseline", guarded, partial);
  assert.equal(windows.B_100.checks.earlyResourceStop.status, "pending");
  assert.equal(compare().status, "pending");
  partial.resources[10].pools.auth.active = 45;
  windows.B_100 = assessWindow("baseline", guarded, partial);
  windows.B_25.environmentSha256 = "b".repeat(64);
  assert.equal(compare().status, "pending");
});

test("calibrated baseline ladder leaves low runs and an ambiguous bracket pending", () => {
  const calibration = { gatewayPerOperation: { A: 1.125, B: 1.25 } };
  const ladder = baselineLadder(calibration);
  assert.deepEqual(ladder.map(({ gatewayQps }) => gatewayQps), [25, 50, 75, 100, 125, 150, 175, 200]);
  assert.deepEqual(ladder.at(-1), {
    gatewayQps: 200, operationsPerSecond: 160, expectedGatewayQps: { A: 180, B: 200 },
  });
  const result = (endpoints) => {
    const { def, windows } = baselineFixture(calibration, endpoints);
    return baselineComparison(def, windows, calibration);
  };
  const partial = result({ A: { through: 50 }, B: { through: 50 } });
  assert.equal(partial.ratio, 1);
  assert.equal(partial.status, "pending");
  assert.deepEqual(partial.endStages, { A: null, B: null });
  const ambiguous = result({ A: { through: 125, fails: true }, B: { through: 100, fails: true } });
  assert.equal(ambiguous.ratio, 0.75);
  assert.equal(ambiguous.status, "pending");
  assert.deepEqual(ambiguous.ratioBounds, { minimum: 0.6, maximum: 1 });
  const fail = result({ A: { through: 125, fails: true }, B: { through: 75, fails: true } });
  assert.equal(fail.status, "fail");
  assert.equal(fail.ratioBounds.maximum, 0.75);
  const capped = result({ A: { through: 200 }, B: { through: 200 } });
  assert.equal(capped.status, "pass");
  assert.deepEqual(capped.endStages, { A: "ceiling", B: "ceiling" });
  assert.deepEqual(capped.ratioBounds, { minimum: 1, maximum: 1 });

  const { def, windows, loads } = baselineFixture(calibration, { A: { through: 200 }, B: { through: 125, fails: true } });
  assert.equal(baselineComparison(def, windows, calibration).status, "fail");
  assert.equal(baselineComparison(def, windows).status, "pending");
  const wrongArrival = assessWindow("baseline", loads.A_200, observed(loads.A_200, 160, 0));
  assert.equal(wrongArrival.checks.traffic.status, "pass");
  windows.A_200 = wrongArrival;
  assert.equal(baselineComparison(def, windows, calibration).status, "pending");
  windows.A_200 = assessWindow("baseline", loads.A_200, observed(loads.A_200, 180, 0));
  def.B.splice(def.B.indexOf("B_50"), 1);
  assert.equal(baselineComparison(def, windows, calibration).status, "pending");
});

test("a stopped stress window keeps the observed prefix and requires confirmed load and matching resource evidence", () => {
  const run = client("burst", 240, "stopped", 1_000_000, "B", 160);
  run.fullWindow = false;
  run.completeAttempt = true;
  run.endedAtMs = run.startsAtMs + 65_200;
  run.stopReason = "error_budget";
  const telemetry = observed(run, 200, 10);
  assert.equal(assessWindow("burst", run, telemetry).checks.earlyErrorStop.status, "fail");
  telemetry.arrivals.splice(30, 1);
  assert.equal(assessWindow("burst", run, telemetry).checks.earlyErrorStop.status, "pending");
  telemetry.arrivals.push({ offsetSeconds: 30, gateway: 200, refresh: 10 });

  run.stopReason = "resource_limit";
  run.resourceGuard = { triggerPhase: run.phase, triggerAtMs: run.startsAtMs + 65_000, observedAtMs: run.endedAtMs };
  telemetry.resourceStop = { runId: run.runId, phase: run.phase, reason: run.stopReason, family: "mysql",
    source: "db1", firstSampleAtMs: run.startsAtMs + 35_000, throughSampleAtMs: run.resourceGuard.triggerAtMs };
  telemetry.resources.forEach((row) => {
    row.mysql.db1.sampledAtMs = run.startsAtMs + row.offsetSeconds * 1000;
    row.mysql.db1.cpuSeconds = Math.max(0, row.offsetSeconds - 35) * 1.8;
  });
  assert.equal(assessWindow("burst", run, telemetry).checks.earlyResourceStop.status, "fail");
  telemetry.resources[11].mysql.db1.cpuSeconds -= 0.5;
  assert.equal(assessWindow("burst", run, telemetry).checks.earlyResourceStop.confirmed, false);
  telemetry.resources[11].mysql.db1.cpuSeconds += 0.5;
  run.resourceGuard.triggerPhase = "previous";
  assert.equal(assessWindow("burst", run, telemetry).checks.earlyResourceStop.confirmed, false);
  run.resourceGuard.triggerPhase = run.phase;

  const disk = { status: "ok", availableBytes: 3 * 1024 * 1024 };
  run.resourceGuard.triggerAtMs = run.startsAtMs + 35_000;
  telemetry.resourceStop = { ...telemetry.resourceStop, family: "disk", throughSampleAtMs: run.resourceGuard.triggerAtMs,
    availableBytes: disk.availableBytes, minFreeBytes: 4 * 1024 * 1024 };
  telemetry.resources[7].disks = { db1: disk };
  const early = assessWindow("burst", run, telemetry);
  assert.equal(early.observedSeconds, 35);
  assert.equal(early.checks.earlyResourceStop.confirmed, true);
  assert.equal(early.checks.earlyResourceStop.status, "pending");
  assert.equal(early.checks.traffic.status, "pending");
});

function recoveryFixture(runId, start = 1_000_000) {
  const pressure = client("cold", 180, runId, start, "B", 80);
  const pressureSummary = assessWindow("cold", pressure, observed(pressure, 100, 5));
  const recoveryStart = start + 180_000;
  const tail = { ...client("cold", 120, runId, recoveryStart + 180_000, "B", 80), phase: "recover",
    sourceWindow: { startsAtMs: recoveryStart, windowSeconds: 300 } };
  const telemetry = observed({ ...tail, ...tail.sourceWindow }, 100, 5, { cpu: 0.35 });
  const refs = ["a", "b", "c"].map((value) => value.repeat(64));
  const members = refs.map((memberRef, index) => ({ memberRef, role: index ? "SECONDARY" : "PRIMARY", state: "ONLINE" }));
  for (const row of telemetry.resources) {
    row.mysqlState = Object.fromEntries(mysqlNodes.map((node, index) => [node, {
      status: "ok", sampledAtMs: recoveryStart + row.offsetSeconds * 1000, memberRef: refs[index],
      readOnly: index !== 0, superReadOnly: index !== 0, members: structuredClone(members),
    }]));
  }
  telemetry.resources.at(-1).recoveryIdentities = {
    status: "ok", sampledAtMs: recoveryStart + 300_000, memberRef: refs[0], mode: "REQUIRED",
    blockedScopes: 0, preparedAuthMutations: 0, pendingIamMutations: 0,
  };
  return { pressureSummary, tail, telemetry };
}

test("concentrated RT assessment requires evidence of the dedicated attempts and rotations", () => {
  const run = client("refresh", 60, "concentrated");
  const target = observed(run, 100, 20);
  run.operations["auth/all"] = { samples: 1200, failures: 2 };
  assert.equal(assessWindow("refresh", run, target).checks.concentratedRefreshPool.status, "pending");
  run.concentratedRefresh = { planned: 1200, attempts: 1200 };
  run.refreshRotation = { rotated: 1198, reused: 0 };
  assert.equal(assessWindow("refresh", run, target).checks.concentratedRefreshPool.status, "pass");
  run.refreshRotation = { rotated: 1197, reused: 1 };
  assert.equal(assessWindow("refresh", run, target).checks.concentratedRefreshPool.status, "fail");
  run.refreshRotation = { rotated: 1198, reused: 0 };
  run.operations["auth/all"].outcomes = { refresh_not_rotated: 1 };
  assert.equal(assessWindow("refresh", run, target).checks.concentratedRefreshPool.status, "fail");
  delete run.operations["auth/all"].outcomes;
  run.concentratedRefresh.attempts = 1199;
  assert.equal(assessWindow("refresh", run, target).checks.concentratedRefreshPool.status, "fail");
});

test("recovery requires a contiguous stress run, three fresh GR views and a primary identity readout", () => {
  const { pressureSummary, tail, telemetry } = recoveryFixture("cold-cycle");
  const windows = { stress: pressureSummary };
  const assess = (after = "stress") => {
    windows.recovered = assessWindow("recovery", tail, telemetry);
    return assessRecoveries(windows, [{ id: "recovered", after }]).cold;
  };
  let coverage = assess();
  assert.equal(windows.recovered.recoveryStatus, "pass");
  assert.deepEqual(coverage, { status: "pending", required: 3, passed: 1, windows: 1 });
  assert.equal(windows.recovered.checks.recoveryTopology.status, "pass");
  assert.equal(windows.recovered.checks.recoveryIdentities.status, "pass");
  assert.equal(assess("other").status, "pending");
  assert.equal(windows.recovered.checks.recoverySequence.status, "pending");
  windows.stress = { ...pressureSummary, startsAtMs: pressureSummary.startsAtMs - 10_000 };
  assess();
  assert.equal(windows.recovered.recoveryStatus, "pending");
  windows.stress = pressureSummary;

  const inTail = telemetry.resources.find(({ offsetSeconds }) => offsetSeconds === 185).mysqlState.db2;
  inTail.members[2].state = "RECOVERING";
  coverage = assess();
  assert.equal(coverage.status, "fail");
  assert.deepEqual(windows.recovered.checks.recoveryTopology, { status: "fail", offsetSeconds: 5 });
  inTail.members[2].state = "ONLINE";
  inTail.sampledAtMs -= 800;
  assess();
  assert.equal(windows.recovered.checks.recoveryTopology.status, "pending");
  inTail.sampledAtMs += 800;

  const end = telemetry.resources.at(-1).recoveryIdentities;
  end.memberRef = telemetry.resources.at(-1).mysqlState.db2.memberRef;
  assess();
  assert.equal(windows.recovered.checks.recoveryIdentities.status, "pending");
  end.memberRef = telemetry.resources.at(-1).mysqlState.db1.memberRef;
  end.pendingIamMutations = 1;
  assess();
  assert.equal(windows.recovered.checks.recoveryIdentities.status, "fail");
  end.pendingIamMutations = 0;
  const planned = tail.sourceWindow;
  tail.sourceWindow = { ...planned, windowSeconds: 285 };
  assess();
  assert.equal(windows.recovered.checks.recoverySequence.status, "pending");
  tail.sourceWindow = planned;

  const definitions = [{ id: "recovered", after: "stress" }];
  for (const index of [2, 3]) {
    const second = recoveryFixture("cold-cycle-" + index, index * 1_000_000);
    windows["stress" + index] = second.pressureSummary;
    windows["recovery" + index] = assessWindow("recovery", second.tail, second.telemetry);
    definitions.push({ id: "recovery" + index, after: "stress" + index });
  }
  windows.recovered = assessWindow("recovery", tail, telemetry);
  assert.equal(assessRecoveries(windows, definitions).cold.status, "pass");
  const overlap = recoveryFixture("overlap");
  windows.stress3 = overlap.pressureSummary;
  windows.recovery3 = assessWindow("recovery", overlap.tail, overlap.telemetry);
  assert.equal(assessRecoveries(windows, definitions).cold.status, "pending");
});

test("campaign binds observations to a unique raw stage and isolates the recovery tail", async (t) => {
  const folder = mkdtempSync(join(tmpdir(), "ledger-assess-"));
  t.after(() => rmSync(folder, { recursive: true, force: true }));
  const eventsFile = join(folder, "run.jsonl");
  const campaignFile = join(folder, "campaign.json");
  const runId = "recovery-run";
  const phase = "recovery";
  const startsAtMs = 1_000_000;
  const event = (operationId, offset, result) => ({
    type: "operation", operationId, phase, entry: "tenant", operation: "profile",
    scheduledAtMs: startsAtMs + offset * 1000, scheduledToFinishMs: 150, dispatchDelayMs: 0, result,
  });
  const generator = (offsetSeconds, cpuUserUs) => ({
    type: "generator_sample", phase, offsetSeconds, cpuUserUs, cpuSystemUs: 20,
    sampledAtMs: startsAtMs + offsetSeconds * 1000, gcCount: 1, gcDurationMs: 1.25,
  });
  const records = [
    { type: "run", version: "B", scenario: "burst", seed: 1 },
    { type: "window", phase, startsAtMs, seconds: 180, browserPlanned: 3, authPlanned: 0 },
    generator(55, 10), generator(60, 20), generator(180, 30),
    event(1, 59, "timeout"), event(2, 60, "ok"), event(3, 179, "timeout"),
    { type: "window_end", phase, sent: 3, refreshed: 0, stopReason: null },
    { type: "complete", fullWindow: true },
  ];
  writeFileSync(eventsFile, records.map((record) => JSON.stringify({ runId, ...record })).join("\n"));
  const tail = await report(eventsFile, phase, { tailSeconds: 120 });
  assert.equal(tail.startsAtMs, startsAtMs + 60_000);
  assert.equal(tail.operations["browser/all"].samples, 2);
  assert.equal(tail.operations["browser/all"].failures, 1);
  assert.equal(tail.fullWindow, true);
  assert.deepEqual(tail.generatorResources.map(({ offsetSeconds }) => offsetSeconds), [0, 120]);
  const window = { id: "after_burst", kind: "recovery", client: "run.jsonl", phase };
  writeFileSync(campaignFile, JSON.stringify({ windows: [window] }));
  const result = await campaign(campaignFile);
  assert.equal(result.windows.after_burst.checks.traffic.status, "pending");
  assert.equal(result.windows.after_burst.checks.browserErrors.status, "fail");
  const targetFile = join(folder, "target.json");
  const target = observed({ ...tail, startsAtMs, windowSeconds: 180 }, 100, 5, { cpu: 0.25 });
  target.arrivals[58].gateway = 0;
  target.authority.push({ endpoint: "/inner/session-authority/access", caller: "gateway",
    startedAtMs: startsAtMs + 70_000, elapsedMs: 4 });
  writeFileSync(targetFile, JSON.stringify(target));
  window.target = "target.json";
  writeFileSync(campaignFile, JSON.stringify({ windows: [window] }));
  const fullTarget = (await campaign(campaignFile)).windows.after_burst;
  assert.equal(fullTarget.checks.target.status, "pass");
  assert.equal(fullTarget.checks.traffic.status, "pass");
  assert.equal(fullTarget.checks.resource.status, "pass");
  assert.equal(fullTarget.latency.authority.all.samples, 1);
  assert.equal(fullTarget.checks.browserErrors.status, "fail");
  records.splice(-1, 0, { type: "guard_stop", phase, reason: "resource_limit" });
  writeFileSync(eventsFile, records.map((record) => JSON.stringify({ runId, ...record })).join("\n"));
  const interrupted = await report(eventsFile, phase);
  assert.equal(interrupted.stopReason, "resource_limit");
  assert.equal(interrupted.completeAttempt, true);
  assert.equal(interrupted.fullWindow, false);
  records[records.length - 2] = { type: "guard_stop", phase: "next", reason: "resource_limit",
    triggerPhase: phase, triggerAtMs: startsAtMs + 180_000, observedAtMs: startsAtMs + 180_050 };
  writeFileSync(eventsFile, records.map((record) => JSON.stringify({ runId, ...record })).join("\n"));
  const boundary = await report(eventsFile, phase);
  assert.equal(boundary.stopReason, "resource_limit");
  assert.equal(boundary.resourceGuard.triggerPhase, phase);
  assert.equal(boundary.resourceGuard.triggerAtMs, startsAtMs + 180_000);
  writeFileSync(campaignFile, JSON.stringify({ windows: [window, { ...window, id: "duplicate" }] }));
  await assert.rejects(campaign(campaignFile), /Duplicate run and phase/);
});
