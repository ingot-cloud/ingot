import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { operationSchedule, run } from "./run.mjs";
import { report } from "./report.mjs";
import { createRefresh } from "./client.mjs";

test("common and mixed workloads preserve agreed operation quotas with reproducible ordering", () => {
  for (const common of [false, true]) {
    const size = common ? 990 : 1000;
    const first = operationSchedule(42, common);
    const second = operationSchedule(42, common);
    const values = Array.from({ length: size }, first);
    assert.deepEqual(values, Array.from({ length: size }, second));
    assert.equal(values.filter(({ entry }) => entry === "platform").length, 100);
    assert.equal(values.filter(({ operation }) => operation === "profile").length, 950);
    assert.equal(values.filter(({ operation }) => operation === "login").length, 20);
    assert.equal(values.filter(({ operation }) => operation === "logout").length, 20);
    const switches = values.filter(({ operation }) => operation === "switch");
    assert.equal(switches.length, common ? 0 : 10);
    assert.ok(switches.every(({ entry }) => entry === "tenant"));
  }
});

test("refresh follows the real Auth envelope, retains standard OAuth support and rejects failure codes", async () => {
  const responses = [
    { code: "S0200", data: { accessToken: "probe-at", refreshToken: "next" } },
    { access_token: "probe-at", refresh_token: "next" },
    { code: "invalid_grant", data: { accessToken: "probe-at", refreshToken: "unusable" } },
    { code: "S0200", data: { accessToken: "probe-at", refreshToken: "last" } },
  ];
  const sent = [];
  const flow = createRefresh("https://auth.test", { clientId: "fixture", clientSecret: "fixture", refreshToken: "initial" },
    async (_step, url, options) => {
      assert.equal(url, "https://auth.test/oauth2/token");
      sent.push(options.body.get("refresh_token"));
      return { payload: responses.shift() };
    });
  assert.deepEqual(await flow.refresh(), { rotated: true });
  assert.deepEqual(await flow.refresh(), { rotated: false });
  await assert.rejects(flow.refresh(), { kind: "business_error" });
  assert.deepEqual(await flow.refresh(), { rotated: true });
  assert.deepEqual(sent, ["initial", "next", "next", "next"]);
});

test("runner exercises both origins, validates identity transitions and records only redacted evidence", async (t) => {
  const folder = mkdtempSync(join(tmpdir(), "ledger-perf-"));
  t.after(() => rmSync(folder, { recursive: true, force: true }));
  const accountList = [];
  const pass = "private-fixture-password";
  const fullScale = process.env.SESSION_LEDGER_PERF_FULL_SCALE === "1";
  const browserSizes = fullScale ? [["platform", 40], ["tenant", 360]] : [["platform", 24], ["tenant", 48]];
  for (const [entry, size] of browserSizes) {
    for (let index = 0; index < size; index++) {
      const tenant = fullScale ? index % 20 : 0;
      accountList.push({
        entry, username: `synthetic-${entry}-${index}`, password: pass, accountId: String(accountList.length + 1),
        tenants: entry === "platform" ? [] : [String(101 + tenant), String(101 + (tenant + 1) % 20)],
        initiallyActive: index < size / 2,
      });
    }
  }

  const accounts = new Map(accountList.map((account) => [account.username, account]));
  const sessions = new Map();
  const transactions = new Map();
  let sequence = 0;
  let loginChallenge = false;
  let plainLogin = false;
  let corruptLogin = false;
  let historical = false;
  let reusableToken;
  const refreshInputs = [];
  const cookie = "__Host-IN_TEST_SESSION";
  const json = (data, headers) => new Response(JSON.stringify({ code: "S0200", data }), { headers });
  const membership = (session) => `${session.account.accountId}-${session.tenantId ?? "platform"}`;
  const authorize = (transaction) => {
    transaction.stage = "COMPLETED";
    transaction.sessionEstablished = true;
    const token = `opaque-private-cookie-${++sequence}`;
    sessions.set(token, transaction);
    return json(transaction, { "Set-Cookie": `${cookie}=${token}; Secure; Path=/; HttpOnly` });
  };
  t.mock.method(globalThis, "fetch", async (url, { method, headers, body }) => {
    const endpoint = new URL(url);
    const path = endpoint.pathname;
    const token = headers.cookie?.split("=").at(1);
    const session = sessions.get(token);
    if (path === "/oauth2/token") {
      assert.match(headers.authorization, /^Basic /);
      const request = new URLSearchParams(body);
      assert.equal(request.get("grant_type"), "refresh_token");
      refreshInputs.push(request.get("refresh_token"));
      const token = request.get("refresh_token");
      return json({ accessToken: pass, refreshToken: token === reusableToken ? token : `${token}-rotated` });
    }
    assert.equal(headers.referer, endpoint.origin + "/");
    if (method !== "GET") assert.equal(headers.origin, endpoint.origin);
    if (path.endsWith("/csrf")) return json({ csrfToken: pass });
    if (path.endsWith("/public-keys")) return historical ? json([{ kid: "old-fixture" }])
      : new Response("fixture", { headers: { "Content-Type": "application/jose" } });
    if (method === "POST" && path.endsWith("/transactions")) {
      const transactionId = `tx-${++sequence}`;
      transactions.set(transactionId, { transactionId });
      return json({ transactionId });
    }
    if (method === "POST" && path.endsWith("/login")) {
      if (loginChallenge) {
        return new Response(JSON.stringify({
          code: "CHALLENGE_REQUIRED", data: { scope: "private-challenge-diagnostics" },
        }), { status: 412 });
      }
      if (historical) assert.equal(headers["In-Crypto-Md"], "h1");
      else assert.ok(body instanceof Uint8Array);
      const login = historical ? JSON.parse(body).data : JSON.parse(new TextDecoder().decode(body));
      assert.equal(login.password, pass);
      const transaction = transactions.get(login.transactionId);
      transaction.account = accounts.get(login.username);
      transaction.tenantId = transaction.account.tenants[0] ?? null;
      const response = corruptLogin ? new Response(new Uint8Array([255])) : transaction.account.entry === "tenant"
        ? json({ stage: "SELECT_TENANT", allows: transaction.account.tenants.map((id) => ({ id })) })
        : authorize(transaction);
      if (!plainLogin && !historical) {
        response.headers.set("Content-Type", "application/vnd.ingot.crypto");
        response.headers.set("In-Crypto-Md", "h2");
        response.headers.set("In-Crypto-Kv", "fixture");
      }
      return response;
    }
    if (path.endsWith("/tenant/select")) {
      const selection = JSON.parse(body);
      const transaction = transactions.get(selection.transactionId);
      assert.equal(transaction.tenantId, selection.tenantId);
      return authorize(transaction);
    }
    if (method === "GET" && (path.includes("/transactions/") || path.includes("/switch-transactions/"))) {
      return json(transactions.get(path.split("/").at(-1)));
    }
    if (!session) return new Response(null, { status: 401 });
    if (path.endsWith("/me")) {
      return json({ appId: session.account.entry + "-admin", domain: session.account.entry.toUpperCase(),
        tenantId: session.tenantId, userId: session.account.accountId, contextVersion: session.transactionId });
    }
    if (session.account.entry === "tenant") {
      assert.equal(headers["In-Bff-Context-Version"], session.transactionId);
    }
    if (path.endsWith("/bootstrap")) {
      return json({ context: { accountId: session.account.accountId, memberId: membership(session),
        domain: session.account.entry.toUpperCase(), tenantId: session.tenantId } });
    }
    if (path.endsWith("/profile")) {
      return json({ accountId: session.account.accountId, member: { memberId: membership(session) } });
    }
    if (path.endsWith("/organizations/query")) {
      return json({ records: session.account.tenants.filter((id) => id !== session.tenantId).map((id) => ({ id })) });
    }
    if (path.endsWith("/switch-transactions")) {
      const transactionId = `tx-${++sequence}`;
      const { tenantId } = JSON.parse(body);
      assert.notEqual(tenantId, session.tenantId);
      const transaction = { transactionId, account: session.account, tenantId, stage: "PREPARED" };
      transactions.set(transactionId, transaction);
      return json(transaction);
    }
    if (path.endsWith("/commit")) {
      sessions.delete(token);
      return authorize(transactions.get(path.split("/").at(-2)));
    }
    if (method === "DELETE" && path.endsWith("/logout")) {
      assert.equal(headers["In-Bff-Context-Version"], session.transactionId);
      sessions.delete(token);
      return json(null);
    }
    throw new Error("Unexpected fixture request");
  });

  const cryptoModule = join(folder, "crypto.mjs");
  writeFileSync(cryptoModule, [
    "export class KeyStore { constructor(options) { this.fetcher = options.fetcher; }",
    '  async refresh() { if (await this.fetcher() !== "fixture") throw new Error("keyset");',
    '    return { generation: 7, suite: "RSA_AES256GCM" }; } }',
    'export async function createEnvelope(store, binding, refresh) {',
    '  if (!refresh || !(await store.refresh())) throw new Error("Missing login refresh");',
    '  return { headers: { "Content-Type": "application/vnd.ingot.crypto" }, body: binding.plaintext, context: { kid: "fixture", suite: "RSA_AES256GCM" } };',
    '}',
    'export function openEnvelope(context, response) { return response.wire; }',
  ].join("\n"));
  const input = join(folder, "input.json");
  const secrets = join(folder, "secrets.json");
  const evidence = join(folder, "evidence.jsonl");
  const coldSignals = { ready: join(folder, "ready"), start: join(folder, "start") };
  writeFileSync(input, JSON.stringify({
    version: "B", scenario: "cold", seed: 42, warmupSeconds: 0, coldSignals, cryptoModule,
    windows: [
      { phase: "measure", durationSeconds: 5, operationsPerSecond: 150, refreshesPerSecond: 5 },
      { phase: "recovery", durationSeconds: 1, operationsPerSecond: 80, refreshesPerSecond: 2 },
    ],
    origins: { platform: "https://platform.test", tenant: "https://tenant.test", auth: "https://auth.test" },
  }));
  writeFileSync(secrets, JSON.stringify({ browsers: accountList,
    refreshes: [{ clientId: "fixture", clientSecret: pass, refreshToken: "private-refresh" }] }), { mode: 0o600 });
  const running = run(["--run", input, secrets, evidence]);
  try {
    for (let attempt = 0; attempt < 50 && !existsSync(coldSignals.ready); attempt++) await sleep(20);
    assert.ok(existsSync(coldSignals.ready));
    assert.ok(!readFileSync(evidence, "utf8").includes('"phase":"measure"'));
  } finally {
    writeFileSync(coldSignals.start, "", { flag: "wx" });
  }
  assert.equal(await running, 0);
  const output = await report(evidence);
  assert.equal(output.fullWindow, true, `unexpected generator omissions: ${output.omittedByGenerator}`);
  assert.equal(output.requests["auth/oauth_refresh"].samples, 25);
  assert.deepEqual(output.refreshRotation, { rotated: 25, reused: 0 });
  assert.ok(output.operations["tenant/switch"].successes > 0);
  assert.ok(output.operations["platform/profile"].successes > 0);
  assert.ok(output.requests["tenant/logout_confirm"].successes > 0);
  assert.equal(output.operations["browser/all"].failures, 0);
  assert.equal(output.artifact.cryptoProtocol, "h2");
  assert.equal(output.keysetRefresh["tenant/RSA_AES256GCM/7"].samples, output.operations["tenant/login"].successes);
  const recovery = await report(evidence, "recovery");
  assert.equal(recovery.fullWindow, true, `unexpected recovery omissions: ${recovery.omittedByGenerator}`);
  assert.equal(recovery.operations["browser/all"].samples, 80);
  assert.equal(recovery.requests["auth/oauth_refresh"].samples, 2);
  const [first, last] = output.generatorResources;
  assert.deepEqual(output.generatorResources.map(({ offsetSeconds }) => offsetSeconds), [0, 5]);
  assert.ok(last.cpuUserUs > first.cpuUserUs && last.cpuSystemUs >= first.cpuSystemUs);
  assert.ok(last.gcCount >= first.gcCount && last.gcDurationMs >= first.gcDurationMs);
  assert.equal(recovery.generatorResources[0].offsetSeconds, 0);
  assert.ok(Math.abs(recovery.generatorResources[0].sampledAtMs - last.sampledAtMs) < 750);
  const raw = readFileSync(evidence, "utf8");
  assert.ok(!raw.includes(pass) && !raw.includes("private-refresh")
    && !raw.includes("opaque-private-cookie") && !raw.includes("synthetic-"));

  const duplicate = join(folder, "duplicate.jsonl");
  const submit = raw.split("\n").find((line) => line.includes('"step":"login_submit"') && line.includes('"phase":"measure"'));
  writeFileSync(duplicate, raw + submit + "\n");
  await assert.rejects(report(duplicate), /Repeated login submission/);
  writeFileSync(duplicate, raw.replace(submit, ""));
  await assert.rejects(report(duplicate), /Missing successful login submission/);
  writeFileSync(duplicate, raw.replace(submit, JSON.stringify({ ...JSON.parse(submit), result: "unauthenticated_response" })));
  await assert.rejects(report(duplicate), /Missing successful login submission/);
  writeFileSync(duplicate, raw.replace('"generation":7', '"generation":0'));
  await assert.rejects(report(duplicate), /Invalid verified login keyset/);

  loginChallenge = true;
  const challenged = join(folder, "challenged.jsonl");
  writeFileSync(input, JSON.stringify({
    version: "A", scenario: "baseline", seed: 42, warmupSeconds: 0, cryptoModule,
    durationSeconds: 1, operationsPerSecond: 1, refreshesPerSecond: 0,
    origins: { platform: "https://platform.test", tenant: "https://tenant.test" },
  }));
  assert.equal(await run(["--run", input, secrets, challenged]), 2);
  const stopped = readFileSync(challenged, "utf8");
  const rows = stopped.trim().split("\n").map(JSON.parse);
  for (const row of [rows.find((record) => record.step === "login_submit"),
    rows.find((record) => record.type === "operation")]) {
    assert.equal(row.result, "challenge_required");
    assert.equal(row.status, 412);
  }
  assert.equal(rows.at(-1).reason, "fixture_login");
  assert.equal(rows.find((record) => record.type === "operation").keyset.generation, 7);
  assert.equal(rows.at(-1).result, "challenge_required");
  assert.ok(!rows.some((row) => row.type === "window") && !stopped.includes("private-challenge-diagnostics"));

  loginChallenge = false;
  plainLogin = true;
  const rejected = join(folder, "plain-login.jsonl");
  assert.equal(await run(["--run", input, secrets, rejected]), 2);
  assert.equal(JSON.parse(readFileSync(rejected, "utf8").trim().split("\n").at(-1)).result, "unexpected_response");
  const plainRecords = readFileSync(rejected, "utf8").trim().split("\n").map(JSON.parse);
  assert.deepEqual(plainRecords.filter((r) => r.step === "login_submit").map((r) => r.result), ["unexpected_response"]);
  plainLogin = false;
  corruptLogin = true;
  const corrupt = join(folder, "corrupt-login.jsonl");
  assert.equal(await run(["--run", input, secrets, corrupt]), 2);
  const corruptRecords = readFileSync(corrupt, "utf8").trim().split("\n").map(JSON.parse);
  assert.deepEqual(corruptRecords.filter((r) => r.step === "login_submit").map((r) => r.result), ["unauthenticated_response"]);
  assert.equal(corruptRecords.at(-1).result, "unauthenticated_response");
  corruptLogin = false;
  const legacyModule = join(folder, "legacy.mjs");
  writeFileSync(legacyModule, [
    "export class KeyStore { constructor(fetcher) { this.fetcher = fetcher; } }",
    "export async function createEnvelopeSession(store) {",
    '  if ((await store.fetcher())[0].kid !== "old-fixture") throw new Error("wrong fixture");',
    '  return { headers: { "In-Crypto-Md": "h1" }, context: "legacy" };',
    "}",
    "export function encryptRequestContent(data, option, context) {",
    '  if (context !== "legacy" || option.mode !== "whole") throw new Error("wrong envelope");',
    "  return { data };",
    "}",
  ].join("\n"));
  const baseline = JSON.parse(readFileSync(input, "utf8"));
  const legacy = { ...baseline, cryptoProtocol: "h1", cryptoModule: legacyModule };
  for (const invalid of [{ ...legacy, version: "B" }, { ...legacy, cryptoProtocol: "auto" },
    { ...legacy, cryptoModule }, { ...baseline, cryptoModule: legacyModule }]) {
    writeFileSync(input, JSON.stringify(invalid));
    await assert.rejects(run(["--check", input, secrets]), /cryptoProtocol|crypto exports/);
  }
  historical = true;
  writeFileSync(input, JSON.stringify(legacy));
  const legacyEvidence = join(folder, "baseline-a.jsonl");
  assert.equal(await run(["--run", input, secrets, legacyEvidence]), 0);
  const old = await report(legacyEvidence);
  assert.equal(old.artifact.cryptoProtocol, "h1");
  assert.equal(old.operations["browser/all"].failures, 0);
  assert.deepEqual(old.keysetRefresh, {});
  assert.ok(!readFileSync(legacyEvidence, "utf8").includes(pass));
  historical = false;
  writeFileSync(input, JSON.stringify(baseline));
  const resourceStopFile = join(folder, "resource-stop.json");
  const guardedEvidence = join(folder, "guarded.jsonl");
  const guardedPlan = JSON.parse(readFileSync(input, "utf8"));
  writeFileSync(input, JSON.stringify({ ...guardedPlan, resourceStopFile, durationSeconds: 5, operationsPerSecond: 2 }));
  const guarded = run(["--run", input, secrets, guardedEvidence]);
  let trace = [];
  for (let attempt = 0; attempt < 100; attempt++) {
    if (existsSync(guardedEvidence)) {
      trace = readFileSync(guardedEvidence, "utf8").trim().split("\n").map(JSON.parse);
      if (trace.some((event) => event.phase === "measure" && event.type === "operation")) break;
    }
    await sleep(20);
  }
  writeFileSync(resourceStopFile, JSON.stringify({ runId: "unrelated-run", reason: "resource_limit" }));
  await sleep(140);
  assert.ok(!readFileSync(guardedEvidence, "utf8").includes('"type":"window_end"'));
  const triggerAtMs = trace.find((event) => event.type === "window").startsAtMs;
  writeFileSync(resourceStopFile, JSON.stringify({ runId: trace[0].runId, reason: "resource_limit",
    phase: "measure", throughSampleAtMs: triggerAtMs }));
  assert.equal(await guarded, 2);
  const draining = await report(guardedEvidence);
  assert.equal(draining.stopReason, "resource_limit");
  assert.equal(draining.resourceGuard.triggerPhase, "measure");
  assert.equal(draining.resourceGuard.triggerAtMs, triggerAtMs);
  assert.ok(draining.resourceGuard.observedAtMs >= triggerAtMs);
  assert.equal(draining.completeAttempt, true);
  assert.equal(draining.fullWindow, false);
  assert.ok(draining.observedOperations > 0 && draining.observedOperations < draining.browserPlanned);

  const concentratedEvidence = join(folder, "concentrated.jsonl");
  const concentrationSeconds = fullScale ? 60 : 1;
  const dedicated = Array.from({ length: concentrationSeconds * 20 }, (_, index) => ({
    clientId: "fixture", clientSecret: pass, refreshToken: "fresh-rt-" + index,
  }));
  writeFileSync(secrets, JSON.stringify({ browsers: accountList, concentratedRefreshes: dedicated,
    refreshes: [{ clientId: "fixture", clientSecret: pass, refreshToken: "ordinary-rt" }] }));
  writeFileSync(input, JSON.stringify({
    version: "B", scenario: "refresh", seed: 42, warmupSeconds: 1, cryptoModule,
    ...(fullScale && { fixtureProfile: "p02" }),
    windows: [
      { phase: "concentrate", durationSeconds: concentrationSeconds, operationsPerSecond: 4, refreshesPerSecond: 20 },
      { phase: "recover", durationSeconds: 1, operationsPerSecond: 4, refreshesPerSecond: 5 },
    ],
    origins: { platform: "https://platform.test", tenant: "https://tenant.test", auth: "https://auth.test" },
  }));
  refreshInputs.length = 0;
  reusableToken = dedicated.at(-1).refreshToken;
  assert.equal(await run(["--run", input, secrets, concentratedEvidence]), 0);
  const following = 5 + dedicated.length;
  assert.equal(refreshInputs.length, following + 5);
  assert.ok(refreshInputs.slice(0, 5).every((value) => value.startsWith("ordinary-rt")));
  assert.deepEqual(refreshInputs.slice(5, following), dedicated.map(({ refreshToken }) => refreshToken));
  assert.ok(refreshInputs.slice(following).every((value) => value.startsWith("ordinary-rt")));
  const concentrated = await report(concentratedEvidence, "concentrate");
  assert.deepEqual(concentrated.concentratedRefresh, { planned: dedicated.length, attempts: dedicated.length });
  assert.deepEqual(concentrated.refreshRotation, { rotated: dedicated.length - 1, reused: 0 });
  assert.equal(concentrated.operations["auth/all"].outcomes.refresh_not_rotated, 1);
  assert.equal((await report(concentratedEvidence, "recover")).concentratedRefresh, undefined);
  const concentratedRaw = readFileSync(concentratedEvidence, "utf8");
  assert.ok(!concentratedRaw.includes("fresh-rt-") && !concentratedRaw.includes("ordinary-rt"));
  const tampered = concentratedRaw.trim().split("\n").map(JSON.parse);
  const dedicatedRecords = tampered.filter((row) => row.concentratedFixture);
  dedicatedRecords[1].concentratedFixture = dedicatedRecords[0].concentratedFixture;
  writeFileSync(concentratedEvidence, tampered.map((row) => JSON.stringify(row)).join("\n"));
  await assert.rejects(report(concentratedEvidence, "concentrate"), /repeated concentrated refresh fixture/);
});

test("P02 fixture check verifies the agreed browser scale and rejects a short or shared concentrated pool", (t) => {
  const folder = mkdtempSync(join(tmpdir(), "ledger-p02-fixture-"));
  t.after(() => rmSync(folder, { recursive: true, force: true }));
  const plan = join(folder, "plan.json");
  const fixture = join(folder, "fixture.json");
  const cryptoModule = join(folder, "crypto.mjs");
  writeFileSync(cryptoModule, "export class KeyStore {};\nexport function createEnvelope() {};\nexport function openEnvelope() {};\n");
  writeFileSync(plan, JSON.stringify({
    version: "B", scenario: "refresh", fixtureProfile: "p02", seed: 1, warmupSeconds: 300, cryptoModule,
    windows: [
      { phase: "measure", durationSeconds: 60, operationsPerSecond: 80, refreshesPerSecond: 20 },
      { phase: "recover", durationSeconds: 240, operationsPerSecond: 80, refreshesPerSecond: 5 },
    ],
    origins: { platform: "https://platform.test", tenant: "https://tenant.test", auth: "https://auth.test" },
  }));
  const browsers = [["platform", 20], ["tenant", 180]].flatMap(([entry, count]) =>
    Array.from({ length: count + 2 }, (_, index) => ({
      entry, username: "private-user-" + index, password: "private-test-password", accountId: String(index + 1),
      initiallyActive: index < count, tenants: entry === "tenant" ? [String(index % 20), String((index + 1) % 20)] : [],
    })));
  const refreshFixture = (refreshToken) => ({ refreshToken, clientId: "fixture", clientSecret: "private-client-secret" });
  const refreshes = [refreshFixture("private-steady-rt")];
  const concentratedRefreshes = Array.from({ length: 1200 }, (_, index) => refreshFixture("private-rt-" + index));
  const cli = () => spawnSync(process.execPath, [fileURLToPath(new URL("run.mjs", import.meta.url)), "--check", plan, fixture],
    { encoding: "utf8" });
  const save = (input) => writeFileSync(fixture, JSON.stringify(input), { mode: 0o600 });
  save({ browsers, refreshes, concentratedRefreshes });
  const result = cli();
  assert.equal(result.status, 0, result.stderr);
  const summary = JSON.parse(result.stdout).fixture;
  assert.deepEqual(summary.entries, { platform: { active: 20, reserve: 2 }, tenant: { active: 180, reserve: 2 } });
  assert.equal(summary.initialTenantOrganizations, 20);
  assert.equal(summary.switchableTenantIdentities, 180);
  assert.equal(summary.concentratedRefreshRequired, 1200);
  assert.ok(!result.stdout.includes("private-"));
  save({ browsers, refreshes: [], concentratedRefreshes });
  assert.match(cli().stderr, /ordinary refresh fixture count/);
  save({ browsers, refreshes, concentratedRefreshes: concentratedRefreshes.slice(1) });
  assert.match(cli().stderr, /independent concentrated refresh fixture count/);
  save({ browsers, refreshes, concentratedRefreshes: [refreshes[0], ...concentratedRefreshes.slice(1)] });
  assert.match(cli().stderr, /duplicate refresh credential/);
  save({ browsers: browsers.slice(1), refreshes, concentratedRefreshes });
  assert.match(cli().stderr, /P02 active browser count/);
});
