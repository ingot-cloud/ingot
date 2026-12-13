import { createHash, randomUUID } from "node:crypto";
import { closeSync, existsSync, openSync, readFileSync, statSync, writeFileSync, writeSync } from "node:fs";
import { monitorEventLoopDelay, performance, PerformanceObserver } from "node:perf_hooks";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";
import { createBrowser, createRefresh, Outcome } from "./client.mjs";

const DEFAULT_HTTP_TIMEOUT = 5_000;
const DEFAULT_OPERATION_TIMEOUT = 20_000;
const STOP_FILE_POLL_MS = 100;
const RESOURCE_STEP_SECONDS = 5;
const CONCENTRATED_REFRESH_RATE = 20;
const P02_ACTIVE_BROWSERS = { platform: 20, tenant: 180 };
const P02_TENANTS = 20;
const P02_CONCENTRATED_SESSIONS = 1_200;
const ENTRIES = ["platform", "tenant"];
const WORKLOAD = [
  ["platform", "profile", 96], ["platform", "login", 2], ["platform", "logout", 2],
  ["tenant", "profile", 854], ["tenant", "login", 18], ["tenant", "logout", 18], ["tenant", "switch", 10],
];
const SCENARIOS = ["calibration", "baseline", "peak", "burst", "refresh", "cold", "outbox"];

function check(value, label) {
  if (!value) throw new Error(`Invalid or missing field: ${label}`);
}

function digest(data) {
  return createHash("sha256").update(data).digest("hex");
}

function httpsOrigin(value, label) {
  const url = URL.canParse(value) && new URL(value);
  check(url && url.protocol === "https:" && url.origin === value, label);
  return value;
}

function checkWindow(window, scenario) {
  check(window && typeof window === "object", "window");
  check(typeof window.phase === "string" && /^[a-z][a-z0-9_]{0,26}$/.test(window.phase)
    && !["fixture", "warmup"].includes(window.phase), "window phase");
  check(Number.isInteger(window.durationSeconds) && window.durationSeconds >= 1 && window.durationSeconds <= 7_200,
    "durationSeconds");
  check(Number.isFinite(window.operationsPerSecond) && window.operationsPerSecond > 0
    && window.operationsPerSecond <= 200 && window.operationsPerSecond * window.durationSeconds >= 1,
    "operationsPerSecond");
  check(Number.isFinite(window.refreshesPerSecond) && window.refreshesPerSecond >= 0
    && window.refreshesPerSecond <= 20, "refreshesPerSecond");
  check(scenario !== "baseline" || window.refreshesPerSecond === 0, "baseline refreshesPerSecond");
}

function concentratedWindow(scenario, refreshRate) {
  return scenario === "refresh" && refreshRate === CONCENTRATED_REFRESH_RATE;
}

function fixtureSummary(browsers, standardRefreshes, concentratedRefreshes, concentratedRequired) {
  const entries = Object.fromEntries(ENTRIES.map((entry) => [entry, { active: 0, reserve: 0 }]));
  const tenants = new Set();
  const initialTenants = new Set();
  let switchableTenants = 0;
  for (const account of browsers) {
    entries[account.entry][account.initiallyActive ? "active" : "reserve"]++;
    for (const tenant of account.tenants) tenants.add(tenant);
    if (account.entry === "tenant" && account.initiallyActive) {
      initialTenants.add(account.tenants[0]);
      if (account.tenants.length > 1) switchableTenants++;
    }
  }
  return { entries, tenantOrganizations: tenants.size, initialTenantOrganizations: initialTenants.size,
    switchableTenantIdentities: switchableTenants, ordinaryRefreshIdentities: standardRefreshes,
    concentratedRefreshIdentities: concentratedRefreshes, concentratedRefreshRequired: concentratedRequired };
}

function configuration(file, secretFile) {
  const raw = readFileSync(file);
  const config = JSON.parse(raw);
  check(["A", "B"].includes(config.version), "version");
  if (config.cryptoProtocol === undefined) config.cryptoProtocol = "h2";
  check(config.cryptoProtocol === "h2" || (config.version === "A" && config.cryptoProtocol === "h1"),
    "cryptoProtocol");
  check(SCENARIOS.includes(config.scenario), "scenario");
  check(config.version === "B" || config.scenario === "baseline", "A only supports baseline");
  check(Number.isSafeInteger(config.seed) && config.seed > 0 && config.seed <= 0xffffffff, "seed");
  check(Number.isInteger(config.warmupSeconds) && config.warmupSeconds >= 0 && config.warmupSeconds <= 600,
    "warmupSeconds");
  check(config.fixtureProfile === undefined || config.fixtureProfile === "p02", "fixtureProfile");
  const windows = config.windows ?? [{
    phase: "measure", durationSeconds: config.durationSeconds,
    operationsPerSecond: config.operationsPerSecond, refreshesPerSecond: config.refreshesPerSecond,
  }];
  check(Array.isArray(windows) && windows.length > 0 && windows.length <= 64, "windows");
  for (const window of windows) checkWindow(window, config.scenario);
  check(new Set(windows.map(({ phase }) => phase)).size === windows.length, "unique phases");
  const dedicatedWindows = windows.filter(({ refreshesPerSecond }) => concentratedWindow(config.scenario, refreshesPerSecond));
  const concentratedRequired = dedicatedWindows.reduce((size, window) =>
    size + Math.floor(window.durationSeconds * window.refreshesPerSecond), 0);
  const needsOrdinaryRefresh = windows.some((window) => window.refreshesPerSecond > 0 && !dedicatedWindows.includes(window))
    || (config.warmupSeconds > 0 && windows[0].refreshesPerSecond > 0);
  if (config.resourceStopFile !== undefined) {
    check(typeof config.resourceStopFile === "string" && config.resourceStopFile.length > 0,
      "resource stop file path");
  }
  if (config.scenario === "cold") {
    check(config.warmupSeconds === 0, "cold stage warmup");
    check(typeof config.coldSignals?.ready === "string" && typeof config.coldSignals?.start === "string"
      && resolve(config.coldSignals.ready) !== resolve(config.coldSignals.start), "cold ready and start files");
    check(!existsSync(config.coldSignals.ready) && !existsSync(config.coldSignals.start), "new cold signal files");
  }
  for (const entry of ENTRIES) httpsOrigin(config.origins?.[entry], `origins.${entry}`);
  check(config.origins.tenant !== config.origins.platform, "distinct browser origins");
  if (needsOrdinaryRefresh || concentratedRequired) httpsOrigin(config.origins?.auth, "origins.auth");
  check(typeof config.cryptoModule === "string" && config.cryptoModule.length > 0, "cryptoModule");
  const cryptoModule = resolve(config.cryptoModule);
  const cryptoDigest = digest(readFileSync(cryptoModule));

  check((statSync(secretFile).mode & 0o077) === 0, "private fixture file permissions");
  const secrets = JSON.parse(readFileSync(secretFile));
  check(Array.isArray(secrets.browsers), "fixture browsers");
  check(Array.isArray(secrets.refreshes), "fixture refreshes");
  const concentratedRefreshes = secrets.concentratedRefreshes ?? [];
  check(Array.isArray(concentratedRefreshes), "fixture concentrated refreshes");
  const occupied = new Set();
  const usernames = new Set();
  for (const account of secrets.browsers) {
    check(ENTRIES.includes(account.entry) && typeof account.initiallyActive === "boolean", "browser entry or activation");
    for (const field of ["username", "password", "accountId"]) {
      check(typeof account[field] === "string" && account[field].length > 0, `browser ${field}`);
    }
    check(Array.isArray(account.tenants) && account.tenants.every((id) => typeof id === "string" && id),
      "browser tenants");
    check(new Set(account.tenants).size === account.tenants.length, "unique tenant IDs");
    check(account.entry === "tenant" ? account.tenants.length > 0 : account.tenants.length === 0, "tenant fixture scope");
    const id = account.entry + ":" + account.accountId;
    const username = account.entry + ":" + account.username;
    check(!occupied.has(id), "duplicate identity");
    check(!usernames.has(username), "duplicate fixture username");
    occupied.add(id);
    usernames.add(username);
  }
  for (const entry of ENTRIES) {
    const accounts = secrets.browsers.filter((account) => account.entry === entry);
    check(accounts.some((account) => account.initiallyActive) && accounts.some((account) => !account.initiallyActive),
      `active and reserve identities for ${entry}`);
  }
  if (config.scenario !== "baseline") {
    check(secrets.browsers.some((account) => account.entry === "tenant" && account.initiallyActive
      && account.tenants.length > 1), "active switch identity");
  }
  const refreshTokens = new Set();
  for (const account of [...secrets.refreshes, ...concentratedRefreshes]) {
    for (const field of ["clientId", "clientSecret", "refreshToken"]) {
      check(typeof account[field] === "string" && account[field].length > 0, `refresh fixture ${field}`);
    }
    check(!refreshTokens.has(account.refreshToken), "duplicate refresh credential");
    refreshTokens.add(account.refreshToken);
  }
  check(!needsOrdinaryRefresh || secrets.refreshes.length > 0, "ordinary refresh fixture count");
  check(concentratedRefreshes.length >= concentratedRequired, "independent concentrated refresh fixture count");
  const fixture = fixtureSummary(secrets.browsers, secrets.refreshes.length, concentratedRefreshes.length, concentratedRequired);
  if (config.fixtureProfile === "p02") {
    for (const entry of ENTRIES) check(fixture.entries[entry].active === P02_ACTIVE_BROWSERS[entry], "P02 active browser count");
    check(fixture.tenantOrganizations === P02_TENANTS, "P02 tenant organization count");
    if (config.scenario === "refresh") {
      check(dedicatedWindows.length && dedicatedWindows.every(({ durationSeconds }) =>
        durationSeconds * CONCENTRATED_REFRESH_RATE >= P02_CONCENTRATED_SESSIONS), "P02 concentrated refresh window size");
    }
  }
  return { config, windows, secrets, concentratedRefreshes, fixture, cryptoModule,
    artifact: { plan: digest(raw), crypto: cryptoDigest, cryptoProtocol: config.cryptoProtocol } };
}

export function operationSchedule(seed, common) {
  let state = seed;
  function random() {
    state ^= state << 13;
    state ^= state >>> 17;
    state ^= state << 5;
    return (state >>> 0) / 0x100000000;
  }
  const pool = WORKLOAD.flatMap(([entry, operation, count]) =>
    common && operation === "switch" ? [] : Array.from({ length: count }, () => ({ entry, operation })));
  let index = pool.length;
  return () => {
    if (index === pool.length) {
      for (let position = pool.length - 1; position > 0; position--) {
        const other = Math.floor(random() * (position + 1));
        [pool[position], pool[other]] = [pool[other], pool[position]];
      }
      index = 0;
    }
    return pool[index++];
  };
}

function clientBank(browsers, refreshes) {
  const groups = Object.fromEntries(ENTRIES.map((entry) =>
    [entry, { sockets: browsers.filter((browser) => browser.entry === entry), cursor: 0 }]));
  groups.auth = { sockets: refreshes, cursor: 0 };
  return ({ entry, operation }) => {
    const group = groups[entry];
    for (let offset = 0; offset < group.sockets.length; offset++) {
      const index = (group.cursor + offset) % group.sockets.length;
      const client = group.sockets[index];
      if (client.busy || client.quarantined) continue;
      if (entry !== "auth" && (client.active === (operation === "login")
        || (operation === "switch" && !client.canSwitch))) continue;
      group.cursor = (index + 1) % group.sockets.length;
      return client;
    }
    return null;
  };
}

function describe(error) {
  if (error instanceof Outcome) return { result: error.kind, status: error.status };
  if (["TimeoutError", "AbortError"].includes(error?.name)) return { result: "timeout" };
  return { result: "transport_error" };
}

export async function run(argv) {
  const [mode, file, secretFile, outputFile] = argv;
  check((mode === "--check" && argv.length === 3) || (mode === "--run" && argv.length === 4),
    "usage: --check PLAN PRIVATE_FIXTURE or --run PLAN PRIVATE_FIXTURE NEW_EVIDENCE_JSONL");
  const { config, windows, secrets, concentratedRefreshes, fixture, cryptoModule, artifact } = configuration(file, secretFile);
  Object.defineProperty(globalThis, "isSecureContext", { value: true, configurable: true });
  const crypto = await import(pathToFileURL(cryptoModule));
  const methods = config.cryptoProtocol === "h1"
    ? [crypto.createEnvelopeSession, crypto.encryptRequestContent]
    : [crypto.createEnvelope, crypto.openEnvelope];
  check([crypto.KeyStore, ...methods].every((value) =>
    typeof value === "function"), "committed front-end crypto exports");

  if (mode === "--check") {
    process.stdout.write(JSON.stringify({ validated: true, version: config.version,
      browserIdentities: secrets.browsers.length, refreshIdentities: secrets.refreshes.length, fixture, artifact }) + "\n");
    return 0;
  }

  const resourceStopFile = config.resourceStopFile && resolve(config.resourceStopFile);
  check(!resourceStopFile || (resourceStopFile !== resolve(outputFile) && !existsSync(resourceStopFile)),
    "new resource stop file");
  const out = openSync(outputFile, "wx", 0o600);
  const runId = randomUUID();
  const timeOrigin = performance.timeOrigin;
  const operator = new AbortController();
  const interrupt = () => operator.abort();
  process.on("SIGINT", interrupt);
  process.on("SIGTERM", interrupt);
  const eventLoop = monitorEventLoopDelay({ resolution: 10 });
  const add = (record) => writeSync(out, JSON.stringify({ runId, ...record }) + "\n");
  const recordTime = (time) => Math.round(timeOrigin + time);
  let gcCount = 0;
  let gcDurationMs = 0;
  const countGc = (entries) => {
    gcCount += entries.length;
    for (const entry of entries) gcDurationMs += entry.duration;
  };
  const gc = new PerformanceObserver((records) => countGc(records.getEntries()));
  const sampleGenerator = (phase, offsetSeconds) => {
    const sampledAtMs = recordTime(performance.now());
    const cpu = process.cpuUsage();
    countGc(gc.takeRecords());
    add({ type: "generator_sample", phase, offsetSeconds, sampledAtMs,
      cpuUserUs: cpu.user, cpuSystemUs: cpu.system, gcCount, gcDurationMs });
  };
  let activePhase = "fixture";
  const resourceStop = resourceStopFile && setInterval(() => {
    if (operator.signal.aborted || !existsSync(resourceStopFile)) return;
    let directive;
    try {
      directive = JSON.parse(readFileSync(resourceStopFile, "utf8"));
    } catch {
      return;
    }
    if (directive?.runId === runId && directive.reason === "resource_limit") {
      add({ type: "guard_stop", phase: activePhase, reason: "resource_limit",
        triggerPhase: [activePhase, "warmup", ...windows.map(({ phase }) => phase)].includes(directive.phase)
          ? directive.phase : activePhase,
        triggerAtMs: Number.isSafeInteger(directive.throughSampleAtMs) ? directive.throughSampleAtMs : null,
        observedAtMs: recordTime(performance.now()) });
      operator.abort(new Outcome("resource_stop"));
    }
  }, STOP_FILE_POLL_MS);
  const interruption = () => operator.signal.reason?.kind === "resource_stop" ? "resource_limit" : "operator";
  const makeClient = (create, origin, fixture) => {
    let context;
    const transport = async (step, url, options, expectation = {}) => {
      const start = performance.now();
      let status = null;
      let result = "ok";
      try {
        const response = await fetch(url, {
          ...options,
          redirect: "error",
          signal: AbortSignal.any([options.signal, AbortSignal.timeout(DEFAULT_HTTP_TIMEOUT)]),
        });
        status = response.status;
        if (expectation.expectedStatus && status === expectation.expectedStatus) {
          await response.body?.cancel();
          return { response };
        }
        if (step === "login_submit" && status === 412) {
          const payload = await response.json().catch((error) => {
            if (!(error instanceof SyntaxError)) throw error;
            return null;
          });
          throw new Outcome(payload?.code === "CHALLENGE_REQUIRED" ? "challenge_required" : "http_error", status);
        }
        if (!response.ok) {
          await response.body?.cancel();
          throw new Outcome("http_error", status);
        }
        if (expectation.expectedStatus) {
          await response.body?.cancel();
          throw new Outcome("unexpected_response", status);
        }
        let payload;
        const contentType = response.headers.get("content-type") ?? "";
        try {
          if (contentType.includes("application/jose")) payload = await response.text();
          else if (contentType.includes("application/vnd.ingot.crypto")) payload = new Uint8Array(await response.arrayBuffer());
          else payload = await response.json();
        } catch (error) {
          if (["TimeoutError", "AbortError"].includes(error?.name)) throw error;
          throw new Outcome("unexpected_response", status);
        }
        if (expectation.decode) payload = await expectation.decode(response, payload);
        if (expectation.envelope && payload?.code !== "S0200") {
          throw new Outcome("business_error", status);
        }
        return { response, payload };
      } catch (error) {
        result = describe(error).result;
        throw error;
      } finally {
        add({ type: "request", phase: context.phase, operationId: context.id,
          entry: context.entry, operation: context.operation, step, status, result,
          startedAtMs: recordTime(start), elapsedMs: performance.now() - start });
      }
    };
    const client = create(origin, fixture, transport);
    return { ...client, active: false, initiallyActive: fixture.initiallyActive,
      bind: (next) => { context = next; } };
  };

  const browsers = secrets.browsers.map((fixture) => makeClient(
    (origin, account, transport) => createBrowser(origin, account, config.version, crypto, transport, config.cryptoProtocol),
    config.origins[fixture.entry], fixture));
  const refreshes = secrets.refreshes.map((fixture) => makeClient(createRefresh, config.origins.auth, fixture));
  const dedicated = concentratedRefreshes.map((fixture) => makeClient(createRefresh, config.origins.auth, fixture));
  const choose = clientBank(browsers, refreshes);
  let dedicatedCursor = 0;
  let sequence = 0;
  let failures = 0;
  const phaseTotals = new Map();

  async function dispatch(client, target, scheduled, phase) {
    const id = ++sequence;
    const sent = performance.now();
    let result = "ok";
    let status;
    let switchStart;
    let refreshRotated;
    let keyset;
    if (!client) {
      result = "generator_capacity";
    } else {
      client.busy = true;
      client.bind({ ...target, id, phase });
      try {
        const outcome = await client[target.operation](AbortSignal.any(
          [operator.signal, AbortSignal.timeout(DEFAULT_OPERATION_TIMEOUT)]),
        () => { switchStart = performance.now(); });
        if (target.operation === "refresh") {
          refreshRotated = outcome.rotated;
          if (target.concentratedFixture && !refreshRotated) throw new Outcome("refresh_not_rotated");
        }
        if (target.operation === "login") client.active = true;
        if (target.operation === "logout") client.active = false;
      } catch (error) {
        ({ result, status } = describe(error));
        if (target.operation !== "profile") client.quarantined = true;
      } finally {
        if (target.operation === "login") keyset = client.loginKeyset();
        client.busy = false;
      }
    }
    const finish = performance.now();
    const totals = phaseTotals.get(phase);
    if (totals) totals.completed++;
    if (result !== "ok") {
      failures++;
      if (totals) totals.failed++;
    }
    add({ type: "operation", phase, operationId: id, ...target, result, status,
      refreshRotated, keyset,
      scheduledAtMs: recordTime(scheduled), startedAtMs: recordTime(sent),
      scheduledToFinishMs: finish - scheduled, dispatchDelayMs: sent - scheduled,
      cutoverMs: switchStart === undefined ? null : finish - switchStart });
    return result;
  }

  const inflight = new Set();
  let writeError;
  function track(task) {
    inflight.add(task);
    void task.then(() => inflight.delete(task), (error) => {
      writeError = error;
      inflight.delete(task);
      operator.abort();
    });
  }

  async function window(phase, seconds, rate, refreshRate, start) {
    const schedule = operationSchedule(config.seed, config.scenario === "baseline");
    const count = Math.floor(seconds * rate);
    const refreshCount = Math.floor(seconds * refreshRate);
    const concentrated = concentratedWindow(config.scenario, refreshRate);
    let sent = 0;
    let refreshed = 0;
    let sampleOffset = 0;
    const launch = (target, scheduled) => track(dispatch(choose(target), target, scheduled, phase));
    activePhase = phase;
    add({ type: "window", phase, startsAtMs: recordTime(start), seconds, browserPlanned: count, authPlanned: refreshCount,
      ...(concentrated && { refreshPool: "concentrated" }) });
    const totals = { completed: 0, failed: 0 };
    phaseTotals.set(phase, totals);
    let errorBudgetExceeded = false;
    let observedAt = start;
    const rolling = [{ at: start, ...totals }];
    while (!operator.signal.aborted && (sent < count || refreshed < refreshCount || sampleOffset <= seconds)) {
      const browserAt = sent < count ? start + sent * 1000 / rate : Infinity;
      const refreshAt = refreshed < refreshCount ? start + refreshed * 1000 / refreshRate : Infinity;
      const sampleAt = sampleOffset <= seconds ? start + sampleOffset * 1_000 : Infinity;
      const scheduled = Math.min(browserAt, refreshAt, sampleAt);
      try {
        while (!operator.signal.aborted && scheduled > performance.now()) {
          await sleep(scheduled - performance.now(), undefined, { signal: operator.signal });
        }
      } catch (error) {
        if (!operator.signal.aborted) throw error;
      }
      if (operator.signal.aborted) break;
      if (scheduled === sampleAt) {
        sampleGenerator(phase, sampleOffset);
        sampleOffset += RESOURCE_STEP_SECONDS;
        continue;
      }
      if (performance.now() - observedAt >= 5_000) {
        observedAt = performance.now();
        rolling.push({ at: observedAt, ...totals });
        while (rolling.length >= 2 && rolling[1].at <= observedAt - 60_000) rolling.shift();
        const oldest = rolling[0];
        if (observedAt - oldest.at >= 60_000
          && (totals.failed - oldest.failed) / (totals.completed - oldest.completed) > 0.05) {
          errorBudgetExceeded = true;
          break;
        }
      }
      if (browserAt <= refreshAt) {
        sent++;
        launch(schedule(), browserAt);
      } else {
        refreshed++;
        const target = { entry: "auth", operation: "refresh" };
        if (concentrated) {
          const fixtureIndex = dedicatedCursor++;
          track(dispatch(dedicated[fixtureIndex], { ...target, concentratedFixture: fixtureIndex + 1 }, refreshAt, phase));
        } else {
          launch(target, refreshAt);
        }
      }
    }
    const stopReason = operator.signal.aborted ? interruption() : errorBudgetExceeded ? "error_budget" : null;
    add({ type: "window_end", phase, sent, refreshed, stopReason, endedAtMs: recordTime(performance.now()) });
    return stopReason === null;
  }

  async function drain() {
    await Promise.allSettled(inflight);
    if (writeError) throw writeError;
  }

  const finishRun = (fullWindow) => add({ type: "complete", fullWindow, failedOperations: failures,
    eventLoopP99Ms: eventLoop.percentile(99) / 1_000_000 });

  try {
    eventLoop.enable();
    gc.observe({ entryTypes: ["gc"] });
    add({ type: "run", version: config.version, scenario: config.scenario, node: process.version,
      seed: config.seed, artifact, fixture, fixtureProfile: config.fixtureProfile,
      browserIdentities: browsers.length, refreshIdentities: refreshes.length });
    for (const client of browsers.filter((browser) => browser.initiallyActive)) {
      if (operator.signal.aborted) {
        add({ type: "stop", reason: interruption() });
        return 2;
      }
      const result = await dispatch(client, { entry: client.entry, operation: "login" }, performance.now(), "fixture");
      if (result !== "ok") {
        add({ type: "stop", reason: "fixture_login", result });
        return 2;
      }
    }
    if (config.warmupSeconds) {
      const first = windows[0];
      const warmup = await window("warmup", config.warmupSeconds, first.operationsPerSecond / 4,
        first.refreshesPerSecond / 4, performance.now() + 250);
      await drain();
      if (!warmup) {
        finishRun(false);
        return 2;
      }
    }
    if (config.scenario === "cold") {
      const { ready, start } = config.coldSignals;
      writeFileSync(ready, JSON.stringify({ ready: true, runId }) + "\n", { flag: "wx", mode: 0o600 });
      add({ type: "ready", phase: "cold_wait" });
      while (!existsSync(start) && !operator.signal.aborted) await sleep(100);
      if (operator.signal.aborted) {
        add({ type: "stop", reason: interruption() });
        return 2;
      }
    }
    eventLoop.reset();
    let start = performance.now() + 250;
    let success = true;
    for (const load of windows) {
      success = await window(load.phase, load.durationSeconds, load.operationsPerSecond, load.refreshesPerSecond, start);
      if (!success) break;
      start += load.durationSeconds * 1_000;
    }
    await drain();
    success &&= !operator.signal.aborted;
    finishRun(success);
    return success ? 0 : 2;
  } finally {
    if (resourceStop) clearInterval(resourceStop);
    gc.disconnect();
    eventLoop.disable();
    process.removeListener("SIGINT", interrupt);
    process.removeListener("SIGTERM", interrupt);
    closeSync(out);
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  try {
    process.exitCode = await run(process.argv.slice(2));
  } catch (error) {
    const message = /^Invalid or missing field: [a-zA-Z0-9._ :/-]+$/.test(error?.message)
      ? error.message : "Runner could not open the plan, fixture, crypto bundle or evidence output.";
    process.stderr.write(message + "\n");
    process.exitCode = 1;
  }
}
