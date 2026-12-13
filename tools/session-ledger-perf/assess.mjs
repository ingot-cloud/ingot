import { readFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { percentile, report } from "./report.mjs";
import { assessRecoveries, recoveryEvidence } from "./recovery-assessment.mjs";

const BUDGETS = {
  baseline: { seconds: 300, error: 0.001 },
  peak: { gateway: 100, refresh: 5, seconds: 1800, error: 0.001 },
  burst: { gateway: 200, refresh: 10, seconds: 240, error: 0.005 },
  refresh: { gateway: 100, refresh: 20, seconds: 60, error: 0.005 },
  cold: { gateway: 100, refresh: 5, seconds: 180, error: 0.005 },
  outbox: { gateway: 100, refresh: 5, seconds: 60, error: 0.005 },
  recovery: { gateway: 100, refresh: 5, seconds: 120, error: 0.001 },
};
const RESOURCE_LIMIT = 0.7;
const STOP_SATURATION = 0.9;
const STOP_SUSTAINED_SECONDS = 30;
const RESOURCE_STEP_SECONDS = 5;
const COUNTER_ROUNDING_TOLERANCE = 1e-9;
const ARRIVAL_TOLERANCE = 0.05;
const ACCESS_ENDPOINT = "/inner/session-authority/access";
const P99_SAMPLE_MIN = 1000;
const BASELINE_P95 = { profile: 250, login: 1000, logout: 1000 };
const BASELINE_GATEWAY_STEPS = [25, 50, 75, 100, 125, 150, 175, 200];
const BASELINE_RATIO = 0.9;
const DB_SERVICES = ["auth", "iam", "member", "security"];

const validNumber = (value) => Number.isFinite(value) && value >= 0;
const count = (value) => Number.isSafeInteger(value) && value >= 0;
const check = (condition, details = {}) => ({ status: condition === null ? "pending" : condition ? "pass" : "fail", ...details });
const sha256 = (value) => typeof value === "string" && /^[0-9a-f]{64}$/.test(value);
const label = (value) => typeof value === "string" && /^[a-zA-Z][a-zA-Z0-9_-]{0,63}$/.test(value);
const knownBudget = (kind) => Object.hasOwn(BUDGETS, kind);

function errors(stat, maximum) {
  const observed = stat?.samples ? stat.failures / stat.samples : null;
  return check(observed === null ? null : observed <= maximum, { observed, maximum });
}

function within(value, target, tolerance) {
  return Math.abs(value - target) <= target * tolerance + Number.EPSILON;
}

function arrivals(target, seconds, gateway, refresh) {
  if (!validNumber(gateway) || !validNumber(refresh) || !Array.isArray(target)) return check(null);
  const samples = new Map();
  for (const row of target) {
    if (!row || !count(row.offsetSeconds) || row.offsetSeconds >= seconds
      || samples.has(row.offsetSeconds) || !count(row.gateway) || !count(row.refresh)) {
      return check(null, { reason: "invalid arrival interval" });
    }
    samples.set(row.offsetSeconds, row);
  }
  if (samples.size !== seconds) return check(null, { reason: "missing arrival interval" });
  const minutes = [];
  let gatewayCount = 0;
  let refreshCount = 0;
  for (let offset = 0; offset < seconds; offset++) {
    const current = samples.get(offset);
    gatewayCount += current.gateway;
    refreshCount += current.refresh;
    if (offset >= 60) {
      const expired = samples.get(offset - 60);
      gatewayCount -= expired.gateway;
      refreshCount -= expired.refresh;
    }
    if (offset < 59) continue;
    const gatewayQps = gatewayCount / 60;
    const refreshQps = refreshCount / 60;
    minutes.push({
      offsetSeconds: offset - 59, gatewayQps, refreshQps,
      inBudget: within(gatewayQps, gateway, ARRIVAL_TOLERANCE)
        && within(refreshQps, refresh, ARRIVAL_TOLERANCE),
    });
  }
  return check(minutes.length ? minutes.every((minute) => minute.inBudget) : null, { minutes });
}

function uniqueLabels(values, expected) {
  return Array.isArray(values) && values.length > 0 && (expected === undefined || values.length === expected)
    && values.every(label) && new Set(values).size === values.length;
}

function windowSlice(rows, start, end, includeEnd = false) {
  if (!Array.isArray(rows) || !rows.every((row) => row && count(row.offsetSeconds))
    || new Set(rows.map((row) => row.offsetSeconds)).size !== rows.length) return null;
  return rows.filter(({ offsetSeconds }) => offsetSeconds >= start && (includeEnd ? offsetSeconds <= end : offsetSeconds < end))
    .map((row) => ({ ...row, offsetSeconds: row.offsetSeconds - start }));
}

function recoveryTarget(target, client) {
  const source = client.sourceWindow;
  if (!source || !target || target.runId !== client.runId || target.phase !== client.phase
    || target.startsAtMs !== source.startsAtMs || target.windowSeconds !== source.windowSeconds) return target;
  const tail = (client.startsAtMs - source.startsAtMs) / 1000;
  return { ...target, startsAtMs: client.startsAtMs, windowSeconds: client.windowSeconds,
    arrivals: windowSlice(target.arrivals, tail, source.windowSeconds),
    resources: windowSlice(target.resources, tail, source.windowSeconds, true),
    authority: Array.isArray(target.authority) && target.authority.every((row) => Number.isSafeInteger(row?.startedAtMs))
      ? target.authority.filter((row) => row.startedAtMs >= client.startsAtMs) : null };
}

function resourceStop(telemetry, client) {
  const trigger = telemetry.resourceStop;
  const guard = client.resourceGuard;
  if (!trigger || !guard || trigger.reason !== "resource_limit" || trigger.runId !== client.runId
    || trigger.phase !== client.phase || guard.triggerPhase !== client.phase
    || !Number.isSafeInteger(trigger.throughSampleAtMs) || guard.triggerAtMs !== trigger.throughSampleAtMs
    || !Number.isSafeInteger(guard.observedAtMs) || guard.observedAtMs < guard.triggerAtMs || !label(trigger.source)) return null;
  const seconds = (trigger.throughSampleAtMs - client.startsAtMs) / 1000;
  if (!count(seconds) || seconds % RESOURCE_STEP_SECONDS !== 0 || seconds > client.windowSeconds) return null;
  const rows = windowSlice(telemetry.resources, 0, seconds, true);
  if (!rows) return null;
  const samples = new Map(rows.map((row) => [row.offsetSeconds, row]));
  const { family, source } = trigger;
  const observed = { family, source, observedSeconds: seconds, triggeredAtMs: trigger.throughSampleAtMs };
  if (family === "disk") {
    const disk = samples.get(seconds)?.disks?.[source];
    return disk?.status === "ok" && count(disk.availableBytes) && disk.availableBytes === trigger.availableBytes
      && count(trigger.minFreeBytes) && trigger.minFreeBytes > 0 && disk.availableBytes <= trigger.minFreeBytes
      ? observed : null;
  }
  const first = (trigger.firstSampleAtMs - client.startsAtMs) / 1000;
  if (!["pool", "mysql"].includes(family) || !Number.isSafeInteger(trigger.firstSampleAtMs)
    || !count(first) || first % RESOURCE_STEP_SECONDS !== 0 || seconds - first < STOP_SUSTAINED_SECONDS) return null;
  let priorCpu;
  for (let offset = first; offset <= seconds; offset += RESOURCE_STEP_SECONDS) {
    const row = samples.get(offset);
    if (family === "pool") {
      const pool = row?.pools?.[source];
      if (!pool || !count(pool.active) || !count(pool.maximum) || pool.maximum === 0
        || pool.active / pool.maximum < STOP_SATURATION - COUNTER_ROUNDING_TOLERANCE) return null;
    } else {
      const cpu = row?.mysql?.[source];
      if (!cpu || !validNumber(cpu.cpuSeconds) || !validNumber(cpu.vcpus) || cpu.vcpus === 0
        || !Number.isSafeInteger(cpu.sampledAtMs)) return null;
      if (priorCpu) {
        const elapsed = (cpu.sampledAtMs - priorCpu.sampledAtMs) / 1000;
        if (elapsed <= 0 || cpu.vcpus !== priorCpu.vcpus
          || (cpu.cpuSeconds - priorCpu.cpuSeconds) / (cpu.vcpus * elapsed)
          < STOP_SATURATION - COUNTER_ROUNDING_TOLERANCE) return null;
      }
      priorCpu = cpu;
    }
  }
  return observed;
}

function resources(telemetry, seconds) {
  const { mysqlNodes, pools, resources: rows } = telemetry;
  if (!uniqueLabels(mysqlNodes, 3) || !uniqueLabels(pools) || !DB_SERVICES.every((name) => pools.includes(name))
    || !Array.isArray(rows)) return check(null);
  const samples = new Map();
  for (const row of rows) {
    if (!row || !count(row.offsetSeconds) || row.offsetSeconds % 5 !== 0 || row.offsetSeconds > seconds
      || samples.has(row.offsetSeconds)) return check(null, { reason: "invalid resource interval" });
    samples.set(row.offsetSeconds, row);
  }
  const cpuPeak = Object.fromEntries(mysqlNodes.map((node) => [node, 0]));
  const poolPeak = Object.fromEntries(pools.map((pool) => [pool, 0]));
  let previous;
  for (let offset = 0; offset <= seconds; offset += 5) {
    const sample = samples.get(offset);
    if (!sample) return check(null, { reason: "missing resource interval", offsetSeconds: offset });
    for (const node of mysqlNodes) {
      const cpu = sample.mysql?.[node];
      if (!cpu || !validNumber(cpu.cpuSeconds) || !validNumber(cpu.vcpus) || cpu.vcpus === 0
        || (previous && (cpu.cpuSeconds < previous.mysql[node].cpuSeconds || cpu.vcpus !== previous.mysql[node].vcpus))) {
        return check(null, { reason: "invalid MySQL CPU counter", node, offsetSeconds: offset });
      }
      if (offset >= 60) {
        const start = samples.get(offset - 60).mysql[node];
        const fraction = (cpu.cpuSeconds - start.cpuSeconds) / (cpu.vcpus * 60);
        cpuPeak[node] = Math.max(cpuPeak[node], fraction);
      }
    }
    for (const pool of pools) {
      const stats = sample.pools?.[pool];
      if (!stats || !count(stats.active) || !count(stats.maximum) || stats.maximum === 0
        || (previous && stats.maximum !== previous.pools[pool].maximum))
        return check(null, { reason: "invalid connection pool sample", pool, offsetSeconds: offset });
      if (offset < seconds) poolPeak[pool] = Math.max(poolPeak[pool], stats.active / stats.maximum);
    }
    previous = sample;
  }
  return check(seconds >= 60 ? [...Object.values(cpuPeak), ...Object.values(poolPeak)]
    .every((fraction) => fraction <= RESOURCE_LIMIT + COUNTER_ROUNDING_TOLERANCE)
    : null, { cpuPeak, poolPeak, maximum: RESOURCE_LIMIT });
}

function mix(client, baseline) {
  const total = client.operations["browser/all"]?.samples ?? 0;
  if (!total) return check(null);
  const op = (name) => (client.operations[`browser/${name}`]?.samples ?? 0) / total;
  const platform = Object.keys(BASELINE_P95)
    .reduce((sum, operation) => sum + (client.operations[`platform/${operation}`]?.samples ?? 0), 0) / total;
  const observed = { platform, profile: op("profile"), login: op("login"), logout: op("logout"), switch: op("switch") };
  const expected = baseline
    ? { platform: 0.10, profile: 95 / 99, login: 2 / 99, logout: 2 / 99, switch: 0 }
    : { platform: 0.10, profile: 0.95, login: 0.02, logout: 0.02, switch: 0.01 };
  return check((!baseline || observed.switch === 0) && !client.operations["platform/switch"]?.samples
    && Object.keys(expected).every((key) => Math.abs(observed[key] - expected[key]) <= 0.01 + Number.EPSILON),
    { observed, expected });
}

function distribution(samples, limits, minimum = P99_SAMPLE_MIN) {
  if (!Array.isArray(samples) || !samples.every(validNumber)) return check(null);
  const sorted = [...samples].sort((a, b) => a - b);
  const p95ms = percentile(sorted, 0.95);
  const p99ms = percentile(sorted, 0.99);
  return check(samples.length < minimum ? null : p95ms <= limits[0] && p99ms <= limits[1],
    { samples: samples.length, minimum, p50ms: percentile(sorted, 0.50), p95ms, p99ms });
}

function authority(trace, client) {
  if (!Array.isArray(trace) || !trace.every((row) => row && row.endpoint === ACCESS_ENDPOINT && label(row.caller)
    && validNumber(row.elapsedMs) && Number.isSafeInteger(row.startedAtMs)
    && row.startedAtMs >= client.startsAtMs && row.startedAtMs < client.startsAtMs + client.windowSeconds * 1000)) return null;
  return trace;
}

function authorityChecks(trace) {
  const byCaller = new Map();
  for (const row of trace ?? []) {
    if (!byCaller.has(row.caller)) byCaller.set(row.caller, []);
    byCaller.get(row.caller).push(row.elapsedMs);
  }
  return {
    all: distribution(trace?.map((row) => row.elapsedMs), [15, 50]),
    callers: Object.fromEntries([...byCaller].map(([caller, sample]) => [caller, distribution(sample, [15, 50])])),
  };
}

export function assessWindow(kind, client, observation) {
  if (!knownBudget(kind)) throw new Error("Unknown scenario window");
  const budget = BUDGETS[kind];
  const telemetry = kind === "recovery" ? recoveryTarget(observation, client) : observation;
  const identity = Boolean(telemetry && typeof client.runId === "string" && client.runId.length
    && Number.isSafeInteger(client.startsAtMs) && Number.isSafeInteger(client.windowSeconds)
    && telemetry.runId === client.runId && telemetry.phase === client.phase
    && telemetry.startsAtMs === client.startsAtMs && telemetry.windowSeconds === client.windowSeconds);
  const expectedScenario = kind === "recovery"
    ? ["burst", "refresh", "cold", "outbox"].includes(client.scenario) : client.scenario === kind;
  const eligible = expectedScenario && client.windowSeconds >= budget.seconds && (kind === "baseline" || client.version === "B");
  const validClient = Boolean(client.fullWindow && eligible);
  const completedStopSeconds = Math.floor((client.endedAtMs - client.startsAtMs) / 1000);
  const errorStop = eligible && client.completeAttempt
    && client.stopReason === "error_budget" && Number.isSafeInteger(client.endedAtMs)
    && completedStopSeconds >= 60 && completedStopSeconds < client.windowSeconds;
  const resource = identity && eligible && client.completeAttempt && client.stopReason === "resource_limit"
    ? resourceStop(telemetry, client) : null;
  const bounded = errorStop || resource !== null;
  const observedSeconds = resource?.observedSeconds ?? (errorStop ? completedStopSeconds : client.windowSeconds);
  const baselineQps = telemetry?.expectedGatewayQps;
  const gatewayQps = kind === "baseline"
    ? (baselineQps > 0 && baselineQps <= 200 ? baselineQps : null) : budget.gateway;
  const trace = identity && kind !== "baseline" ? authority(telemetry.authority, client) : null;
  const traffic = identity && (validClient || bounded)
    ? arrivals(bounded ? windowSlice(telemetry.arrivals, 0, observedSeconds) : telemetry.arrivals,
      observedSeconds, gatewayQps, budget.refresh ?? 0) : check(null);
  const checks = {
    client: check(validClient || bounded ? true : null),
    target: check(identity ? true : null),
    traffic,
    workload: mix(client, kind === "baseline"),
    browserErrors: errors(client.operations["browser/all"], budget.error),
    authErrors: (budget.refresh ?? 0) > 0 ? errors(client.operations["auth/all"], budget.error) : null,
    resource: identity && (validClient || bounded)
      ? resources(bounded ? { ...telemetry, resources: windowSlice(telemetry.resources, 0, observedSeconds, true) } : telemetry,
        observedSeconds) : check(null),
    earlyErrorStop: client.stopReason === "error_budget"
      ? check(errorStop && traffic.status === "pass" ? false : null, { observedSeconds }) : null,
    earlyResourceStop: client.stopReason === "resource_limit"
      ? check(resource && traffic.status === "pass" ? false : null, { observedSeconds, confirmed: Boolean(resource), ...resource }) : null,
  };
  if (kind === "baseline") {
    checks.baselineLatency = Object.fromEntries(Object.entries(BASELINE_P95).map(([name, ceiling]) => {
      const group = client.operations[`browser/${name}`];
      return [name, check(group?.samples >= 100 ? group.p95ms <= ceiling : null,
        { samples: group?.samples ?? 0, p95ms: group?.p95ms ?? null, ceiling })];
    }));
  }
  if (kind === "refresh") {
    const pool = client.concentratedRefresh;
    const results = client.operations["auth/all"];
    const unchanged = results?.outcomes?.refresh_not_rotated ?? 0;
    checks.concentratedRefreshPool = validClient && pool && results ? check(
      pool.planned === budget.refresh * client.windowSeconds && pool.attempts === pool.planned
      && pool.attempts === results.samples && client.refreshRotation?.rotated === results.samples - results.failures
      && client.refreshRotation?.reused === 0 && unchanged === 0, { ...pool, unchanged },
    ) : check(null);
  }
  if (kind === "recovery") Object.assign(checks, recoveryEvidence(identity && validClient ? telemetry : null, client));
  return {
    kind, version: client.version, scenario: client.scenario, runId: client.runId, phase: client.phase,
    ...(client.artifact?.cryptoProtocol && {
      cryptoProtocol: client.artifact.cryptoProtocol, cryptoSha256: client.artifact.crypto, keysetRefresh: client.keysetRefresh,
    }),
    environmentSha256: identity && sha256(telemetry.environmentSha256) ? telemetry.environmentSha256 : null,
    startsAtMs: client.startsAtMs, windowSeconds: client.windowSeconds,
    fullWindow: validClient, observedSeconds,
    ...(kind === "recovery" && { sourceWindow: client.sourceWindow ?? {
      startsAtMs: client.startsAtMs, windowSeconds: client.windowSeconds,
    } }),
    seed: client.seed, browserPlanned: client.browserPlanned, browserGoodputPerSecond: client.browserGoodputPerSecond,
    checks, latency: kind === "baseline" ? null : {
      authority: authorityChecks(trace),
      switch: distribution(validClient ? client.switchSamplesMs : null, [500, 1000]),
    },
    authoritySamples: trace,
    switchSamplesMs: validClient ? client.switchSamplesMs : null,
  };
}

function stableChecks(window) {
  const checks = window.checks;
  const stop = checks.earlyErrorStop ?? checks.earlyResourceStop;
  if (stop) return [checks.client, checks.target, checks.traffic, stop];
  return [checks.client, checks.target, checks.traffic, checks.workload, checks.browserErrors,
    ...Object.values(checks.baselineLatency ?? {})];
}

export function baselineLadder(calibration) {
  const factors = calibration?.gatewayPerOperation;
  const extra = calibration?.extraGatewayQps ?? [];
  if (![factors?.A, factors?.B].every((value) => Number.isFinite(value) && value >= 1)
    || !Array.isArray(extra) || !extra.every((qps) => Number.isFinite(qps) && qps > 0 && qps < BASELINE_GATEWAY_STEPS.at(-1))) {
    return null;
  }
  const maximum = Math.max(factors.A, factors.B);
  return [...new Set([...BASELINE_GATEWAY_STEPS, ...extra])].sort((a, b) => a - b).map((gatewayQps) => ({
    gatewayQps,
    operationsPerSecond: gatewayQps / maximum,
    expectedGatewayQps: { A: gatewayQps * (factors.A / maximum), B: gatewayQps * (factors.B / maximum) },
  }));
}

function achievedStep(row, ladder) {
  const matches = ladder.filter(({ operationsPerSecond }) => Math.floor(row.windowSeconds * operationsPerSecond) === row.browserPlanned);
  if (matches.length !== 1) return null;
  const step = matches[0];
  const minutes = row.checks.traffic.minutes;
  if (!Array.isArray(minutes) || !minutes.length
    || !minutes.every(({ gatewayQps }) => within(gatewayQps, step.expectedGatewayQps[row.version], ARRIVAL_TOLERANCE))) return null;
  return step;
}

function stableBound(steps, ladder) {
  const stable = (row) => stableChecks(row).every((result) => result.status === "pass");
  const ordered = steps.map((row) => ({ row, step: achievedStep(row, ladder) }));
  if (ordered.some(({ step }) => !step)) return null;
  ordered.sort((left, right) => left.step.gatewayQps - right.step.gatewayQps);
  if (ordered.some(({ step }, index) => step !== ladder[index])) return null;
  const standard = ordered.filter(({ step }) => BASELINE_GATEWAY_STEPS.includes(step.gatewayQps));
  if (standard.some(({ row }, index) => index > 0 && row.startsAtMs < standard[index - 1].row.startsAtMs)) return null;
  const firstFailure = ordered.findIndex(({ row }) => !stable(row));
  if (firstFailure >= 0 && firstFailure !== ordered.length - 1) return null;
  const lastStable = ordered.findLast(({ row }) => stable(row))?.row;
  const goodput = lastStable?.browserGoodputPerSecond ?? null;
  if (lastStable && (!validNumber(goodput) || goodput > lastStable.browserPlanned / lastStable.windowSeconds)) return null;
  const terminal = ordered.at(-1);
  if (firstFailure >= 0) return { goodput, maximum: terminal.step.operationsPerSecond, endedAt: "first_failure" };
  if (terminal.step === ladder.at(-1)) return { goodput, maximum: goodput, endedAt: "ceiling" };
  return { goodput, maximum: null, endedAt: null };
}

export function baselineComparison(round, windows, calibration) {
  const a = Array.isArray(round.A) ? round.A.map((id) => windows[id]) : null;
  const b = Array.isArray(round.B) ? round.B.map((id) => windows[id]) : null;
  if (!["AB", "BA"].includes(round.order) || !a?.length || !b?.length)
    return check(null, { reason: "missing paired windows" });
  if (!a.every((row) => row?.kind === "baseline" && row.version === "A")
    || !b.every((row) => row?.kind === "baseline" && row.version === "B"))
    return check(null, { reason: "invalid paired windows" });
  const all = [...a, ...b];
  const ladder = baselineLadder(calibration);
  const { environmentSha256, seed } = all[0];
  if (!environmentSha256 || !Number.isSafeInteger(seed)
    || !all.every((row) => row.environmentSha256 === environmentSha256 && row.seed === seed)
    || a.some((row) => b.some((other) => row.runId === other.runId)))
    return check(null, { reason: "unmatched environment or workload seed" });
  const slots = round.order === "AB" ? [a, b] : [b, a];
  if (Math.max(...slots[0].map((row) => row.startsAtMs + row.observedSeconds * 1000))
    > Math.min(...slots[1].map((row) => row.startsAtMs)))
    return check(null, { reason: "overlapping or reversed version slots" });
  if (!ladder) return check(null, { reason: "missing calibrated baseline ladder" });
  for (const slot of slots) {
    const chronological = [...slot].sort((left, right) => left.startsAtMs - right.startsAtMs);
    if (chronological.some((row, index) => index > 0
      && chronological[index - 1].startsAtMs + chronological[index - 1].observedSeconds * 1000 > row.startsAtMs)) {
      return check(null, { reason: "overlapping windows in a version slot" });
    }
  }
  if (all.some((row) => stableChecks(row).some((result) => result.status === "pending")
    || row.checks.traffic.status !== "pass"
    || (!row.checks.earlyErrorStop && !row.checks.earlyResourceStop && row.checks.workload.status !== "pass")))
    return check(null, { reason: "incomplete or unmatched stable-window observation" });
  const aBound = stableBound(a, ladder);
  const bBound = stableBound(b, ladder);
  if (!aBound || !bBound) return check(null, { reason: "measured stages do not match the calibrated ladder" });
  const aGoodput = aBound.goodput;
  const bGoodput = bBound.goodput;
  const measured = {
    aGoodput, bGoodput, ratio: aGoodput && bGoodput !== null ? bGoodput / aGoodput : null, environmentSha256,
    endStages: { A: aBound.endedAt, B: bBound.endedAt },
    runIds: [...new Set(all.map((window) => window.runId))],
    startsAtMs: Math.min(...all.map((window) => window.startsAtMs)),
    endsAtMs: Math.max(...all.map((window) => window.startsAtMs + window.observedSeconds * 1000)),
  };
  if (!aGoodput || aBound.maximum === null || bBound.maximum === null)
    return check(null, { ...measured, reason: "ladder needs a stable reference and an observed endpoint for each version" });
  const limits = { minimum: (bGoodput ?? 0) / aBound.maximum, maximum: bBound.maximum / aGoodput };
  const result = limits.minimum >= BASELINE_RATIO ? true : limits.maximum < BASELINE_RATIO ? false : null;
  return check(result, { ...measured, ratioBounds: limits,
    ...(result === null && { reason: "adjacent steps are needed to resolve the throughput threshold" }) });
}

export function scenarioLatency(kind, windows) {
  const eligible = Object.values(windows).filter((item) => item.kind === kind);
  const minimumWindows = kind === "burst" ? 3 : 1;
  if (eligible.length < minimumWindows || eligible.some((item) => item.checks.traffic.status !== "pass"
    || !item.authoritySamples?.length || !item.switchSamplesMs?.length)) {
    return { status: "pending", windows: eligible.length, minimumWindows };
  }
  const authority = authorityChecks(eligible.flatMap((item) => item.authoritySamples));
  const cutover = distribution(eligible.flatMap((item) => item.switchSamplesMs), [500, 1000]);
  const statuses = [authority.all.status, cutover.status,
    ...eligible.flatMap((item) => [item.latency.authority.all.status, item.latency.switch.status])
      .filter((status) => status === "fail")];
  return { status: statuses.includes("fail") ? "fail" : statuses.includes("pending") ? "pending" : "pass",
    windows: eligible.length, minimumWindows, authority, switch: cutover };
}

export function pairedResult(comparisons) {
  if (comparisons.some((item) => item.status === "fail")) return "fail";
  const [first, second] = comparisons;
  if (comparisons.length !== 2 || first.order !== "AB" || second.order !== "BA"
    || first.status !== "pass" || second.status !== "pass"
    || first.environmentSha256 !== second.environmentSha256 || first.endsAtMs > second.startsAtMs
    || first.runIds.some((runId) => second.runIds.includes(runId))) return "pending";
  return "pass";
}

export async function campaign(file) {
  const parts = JSON.parse(await readFile(file, "utf8"));
  if (!parts || !Array.isArray(parts.windows) || !parts.windows.length) throw new Error("Missing measurement windows");
  const root = dirname(resolve(file));
  const windows = Object.create(null);
  const seenStages = new Set();
  for (const entry of parts.windows) {
    if (!label(entry?.id) || Object.hasOwn(windows, entry.id) || !knownBudget(entry.kind)) throw new Error("Invalid window definition");
    const observation = entry.target ? JSON.parse(await readFile(resolve(root, entry.target), "utf8")) : null;
    const client = await report(resolve(root, entry.client), entry.phase ?? "measure", {
      includeSwitchSamples: true, ...(entry.kind === "recovery" && { tailSeconds: 120 }),
    });
    const stage = JSON.stringify([client.runId, client.phase]);
    if (seenStages.has(stage)) throw new Error("Duplicate run and phase");
    seenStages.add(stage);
    windows[entry.id] = assessWindow(entry.kind, client, observation);
  }
  const comparisons = (parts.baselineRounds ?? []).map((round) => ({
    order: round.order, ...baselineComparison(round, windows, parts.baselineCalibration),
  }));
  const recovery = assessRecoveries(windows, parts.windows);
  return {
    windows: Object.fromEntries(Object.entries(windows).map(([id, { authoritySamples, switchSamplesMs, ...summary }]) => [id, summary])),
    peakLatency: scenarioLatency("peak", windows), burstLatency: scenarioLatency("burst", windows),
    baselineLadder: baselineLadder(parts.baselineCalibration),
    baselineRounds: comparisons,
    baselineStatus: pairedResult(comparisons),
    recovery,
  };
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  try {
    if (process.argv.length === 4 && process.argv[2] === "--baseline-ladder") {
      const ladder = baselineLadder(JSON.parse(await readFile(process.argv[3], "utf8")));
      if (!ladder) throw new Error("Invalid baseline calibration");
      process.stdout.write(JSON.stringify(ladder, null, 2) + "\n");
    } else {
      if (process.argv.length !== 3) throw new Error("Usage: node assess.mjs CAMPAIGN_JSON | --baseline-ladder CALIBRATION_JSON");
      process.stdout.write(JSON.stringify(await campaign(process.argv[2]), null, 2) + "\n");
    }
  } catch (error) {
    process.stderr.write((/^(Usage: node assess\.mjs CAMPAIGN_JSON \| --baseline-ladder CALIBRATION_JSON|Invalid baseline calibration|Missing measurement windows|Invalid window definition|Duplicate run and phase)$/
      .test(error?.message) ? error.message : "Could not evaluate the campaign evidence.") + "\n");
    process.exitCode = 1;
  }
}
