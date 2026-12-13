import { createReadStream } from "node:fs";
import { resolve } from "node:path";
import { createInterface } from "node:readline";
import { pathToFileURL } from "node:url";

export function percentile(values, fraction) {
  if (!values.length) return null;
  return values[Math.max(0, Math.ceil(values.length * fraction) - 1)];
}

function group(map, key) {
  if (!map.has(key)) map.set(key, { latencies: [], failures: 0, results: {} });
  return map.get(key);
}

function collect(map, key, record, latency) {
  const outcome = group(map, key);
  outcome.latencies.push(latency);
  const label = record.status && record.result !== "ok" ? `${record.result}/${record.status}` : record.result;
  outcome.results[label] = (outcome.results[label] ?? 0) + 1;
  if (record.result !== "ok") outcome.failures++;
}

function table(groups) {
  return Object.fromEntries([...groups].sort(([first], [second]) => first.localeCompare(second))
    .map(([key, summary]) => {
      const samples = summary.latencies.length;
      const sorted = summary.latencies.sort((a, b) => a - b);
      return [key, {
        samples, successes: samples - summary.failures, failures: summary.failures,
        errorFraction: samples ? summary.failures / samples : null,
        p50ms: percentile(sorted, 0.50), p95ms: percentile(sorted, 0.95), p99ms: percentile(sorted, 0.99),
        outcomes: summary.results,
      }];
    }));
}

export async function report(file, phase = "measure", { tailSeconds, includeSwitchSamples = false } = {}) {
  let header;
  let window;
  let end;
  let completion;
  let guardStop;
  const operations = new Map();
  const requests = new Map();
  const keysets = new Map();
  const loginSubmissions = new Map();
  const bySecond = new Map();
  const switchSamplesMs = [];
  const generatorResources = [];
  let previousGenerator;
  const operationIds = new Set();
  const usedConcentrated = new Set();
  const concentratedPhases = new Set();
  let concentratedAttempts = 0;
  let omittedByGenerator = 0;
  let intended = 0;
  let intendedAuth = 0;
  let startsAtMs;
  let windowSeconds;
  const delay = [];
  const refreshRotation = { rotated: 0, reused: 0 };
  const lines = createInterface({ input: createReadStream(file), crlfDelay: Infinity });
  for await (const line of lines) {
    if (!line.trim()) continue;
    const record = JSON.parse(line);
    if (!header) {
      if (record.type !== "run") throw new Error("Missing run header");
      header = record;
      continue;
    }
    if (header.runId !== record.runId) throw new Error("Evidence file mixes runs");
    if (record.type === "request" && record.step === "login_submit") {
      if (loginSubmissions.has(record.operationId)) throw new Error("Repeated login submission");
      loginSubmissions.set(record.operationId, record);
    }
    if (record.type === "operation" && record.operation === "login" && header.artifact?.cryptoProtocol) {
      const submission = loginSubmissions.get(record.operationId);
      if (record.result === "ok" && (!submission || submission.result !== "ok"
        || submission.phase !== record.phase || submission.entry !== record.entry
        || submission.operation !== "login" || !(submission.status >= 200 && submission.status < 300))) {
        throw new Error("Missing successful login submission");
      }
      if (header.artifact.cryptoProtocol === "h2" && (record.result === "ok" || record.keyset || submission)) {
        const { generation, suite, refreshMs } = record.keyset ?? {};
        if (!Number.isSafeInteger(generation) || generation < 1 || !["RSA_AES256GCM", "SM2_SM4GCM"].includes(suite)
          || !Number.isFinite(refreshMs) || refreshMs < 0) throw new Error("Invalid verified login keyset");
      }
    }
    if (record.type === "window" && record.refreshPool === "concentrated") concentratedPhases.add(record.phase);
    if (record.type === "operation" && record.concentratedFixture !== undefined) {
      const index = record.concentratedFixture;
      if (!concentratedPhases.has(record.phase) || record.entry !== "auth" || record.operation !== "refresh"
        || !Number.isSafeInteger(index) || index <= 0
        || !Number.isSafeInteger(header.fixture?.concentratedRefreshIdentities)
        || index > header.fixture.concentratedRefreshIdentities || usedConcentrated.has(index)) {
        throw new Error("Invalid or repeated concentrated refresh fixture");
      }
      usedConcentrated.add(index);
    }
    if (record.type === "complete") completion = record;
    if (record.type === "guard_stop" && record.reason === "resource_limit"
      && (record.phase === phase || record.triggerPhase === phase)) {
      guardStop = { triggerPhase: record.triggerPhase ?? record.phase, triggerAtMs: record.triggerAtMs ?? null,
        observedAtMs: record.observedAtMs ?? null };
    }
    if (record.phase !== phase) continue;
    if (record.type === "window") {
      if (window) throw new Error("Duplicate window in run");
      window = record;
      if (!Number.isSafeInteger(window.startsAtMs) || !Number.isSafeInteger(window.seconds) || window.seconds < 1
        || !Number.isSafeInteger(window.browserPlanned) || window.browserPlanned < 1
        || !Number.isSafeInteger(window.authPlanned) || window.authPlanned < 0) {
        throw new Error("Invalid run window");
      }
      windowSeconds = tailSeconds === undefined ? window.seconds : Math.min(tailSeconds, window.seconds);
      if (!Number.isSafeInteger(windowSeconds) || windowSeconds < 1)
        throw new Error("Invalid measurement duration");
      startsAtMs = window.startsAtMs + (window.seconds - windowSeconds) * 1000;
    }
    if (record.type === "window_end") {
      if (end || !window) throw new Error("Unexpected end of window");
      end = record;
    }
    if (record.type === "generator_sample") {
      const { offsetSeconds, sampledAtMs, cpuUserUs, cpuSystemUs, gcCount, gcDurationMs } = record;
      if (!window || !Number.isSafeInteger(offsetSeconds) || offsetSeconds % 5 !== 0
        || offsetSeconds < 0 || offsetSeconds > window.seconds || !Number.isSafeInteger(sampledAtMs)
        || ![cpuUserUs, cpuSystemUs, gcCount].every((value) => Number.isSafeInteger(value) && value >= 0)
        || !Number.isFinite(gcDurationMs) || gcDurationMs < 0
        || (previousGenerator && (offsetSeconds <= previousGenerator.offsetSeconds
          || sampledAtMs < previousGenerator.sampledAtMs || cpuUserUs < previousGenerator.cpuUserUs
          || cpuSystemUs < previousGenerator.cpuSystemUs || gcCount < previousGenerator.gcCount
          || gcDurationMs < previousGenerator.gcDurationMs))) throw new Error("Invalid generator resource sample");
      previousGenerator = record;
      const plannedAt = window.startsAtMs + offsetSeconds * 1000;
      if (plannedAt >= startsAtMs) {
        generatorResources.push({ offsetSeconds: (plannedAt - startsAtMs) / 1000,
          sampledAtMs, cpuUserUs, cpuSystemUs, gcCount, gcDurationMs });
      }
    }
    if (record.type === "operation") {
      if (!window || !Number.isSafeInteger(record.operationId) || operationIds.has(record.operationId)
        || !Number.isSafeInteger(record.scheduledAtMs) || record.scheduledAtMs < window.startsAtMs
        || record.scheduledAtMs >= window.startsAtMs + window.seconds * 1000
        || !Number.isFinite(record.scheduledToFinishMs) || record.scheduledToFinishMs < 0
        || !Number.isFinite(record.dispatchDelayMs) || record.dispatchDelayMs < 0
        || (record.cutoverMs != null && (!Number.isFinite(record.cutoverMs) || record.cutoverMs < 0))) {
        throw new Error("Invalid or duplicate operation sample");
      }
      operationIds.add(record.operationId);
      intended++;
      if (record.entry === "auth") intendedAuth++;
      if (record.concentratedFixture !== undefined) concentratedAttempts++;
      if (record.result === "generator_capacity") omittedByGenerator++;
      if (record.scheduledAtMs < startsAtMs || record.scheduledAtMs >= startsAtMs + windowSeconds * 1000) continue;
      if (record.operation === "refresh" && record.result === "ok" && typeof record.refreshRotated === "boolean") {
        refreshRotation[record.refreshRotated ? "rotated" : "reused"]++;
      }
      if (record.operation === "login" && record.keyset && header.artifact?.cryptoProtocol === "h2") {
        const { generation, suite, refreshMs } = record.keyset;
        collect(keysets, `${record.entry}/${suite}/${generation}`, record, refreshMs);
      }
      delay.push(record.dispatchDelayMs);
      const latency = record.operation === "switch"
        ? record.cutoverMs ?? record.scheduledToFinishMs : record.scheduledToFinishMs;
      collect(operations, `${record.entry}/${record.operation}`, record, latency);
      if (record.entry !== "auth") collect(operations, `browser/${record.operation}`, record, latency);
      collect(operations, record.entry === "auth" ? "auth/all" : "browser/all", record, record.scheduledToFinishMs);
      if (includeSwitchSamples && record.operation === "switch") switchSamplesMs.push(latency);
    }
    if (record.type === "request") {
      if (!window || !Number.isFinite(record.startedAtMs) || !Number.isFinite(record.elapsedMs) || record.elapsedMs < 0)
        throw new Error("Invalid request sample");
      if (tailSeconds !== undefined && record.startedAtMs < startsAtMs) continue;
      collect(requests, `${record.entry}/${record.step}`, record, record.elapsedMs);
      const second = Math.floor((record.startedAtMs - startsAtMs) / 1000);
      if (!bySecond.has(second)) bySecond.set(second, { browser: 0, refresh: 0 });
      bySecond.get(second)[record.entry === "auth" ? "refresh" : "browser"]++;
    }
  }
  if (!header) throw new Error("Empty evidence file");
  if (window) {
    for (let second = 0; second < windowSeconds; second++) {
      if (!bySecond.has(second)) bySecond.set(second, { browser: 0, refresh: 0 });
    }
  }
  const byOperation = table(operations);
  const completeAttempt = Boolean(completion && end && window
    && intendedAuth === end.refreshed && intended - intendedAuth === end.sent && omittedByGenerator === 0
    && (window.refreshPool !== "concentrated" || concentratedAttempts === intendedAuth));
  const stopReason = end?.stopReason ?? (guardStop ? "resource_limit" : null);
  return {
    runId: header.runId, version: header.version, scenario: header.scenario, phase, artifact: header.artifact,
    seed: header.seed, startsAtMs: startsAtMs ?? null, windowSeconds: windowSeconds ?? null,
    browserPlanned: window?.browserPlanned ?? null,
    stopReason, endedAtMs: end?.endedAtMs ?? null, completeAttempt,
    ...(guardStop && { resourceGuard: guardStop }),
    ...(window && window.seconds !== windowSeconds && {
      sourceWindow: { startsAtMs: window.startsAtMs, windowSeconds: window.seconds },
    }),
    fullWindow: Boolean(completeAttempt && !stopReason
      && end.sent === window.browserPlanned && end.refreshed === window.authPlanned),
    omittedByGenerator, observedOperations: intended,
    browserGoodputPerSecond: window && end ? (byOperation["browser/all"]?.successes ?? 0) / windowSeconds : null,
    dispatchP99Ms: percentile(delay.sort((a, b) => a - b), 0.99),
    eventLoopP99Ms: completion?.eventLoopP99Ms ?? null,
    operations: byOperation, requests: table(requests),
    keysetRefresh: table(keysets),
    refreshRotation,
    ...(header.fixture && { fixture: header.fixture, fixtureProfile: header.fixtureProfile }),
    ...(window?.refreshPool === "concentrated" && { concentratedRefresh: {
      planned: window.authPlanned, attempts: concentratedAttempts,
    } }),
    ...(generatorResources.length && { generatorResources }),
    ...(includeSwitchSamples ? { switchSamplesMs } : {}),
    dispatchesBySecond: [...bySecond].sort(([a], [b]) => a - b)
      .map(([offsetSeconds, counts]) => ({ offsetSeconds, ...counts })),
  };
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  try {
    if (process.argv.length < 3 || process.argv.length > 4) throw new Error("Evidence file is required");
    process.stdout.write(JSON.stringify(await report(process.argv[2], process.argv[3]), null, 2) + "\n");
  } catch {
    process.stderr.write("Could not read a single run from the evidence JSONL.\n");
    process.exitCode = 1;
  }
}
