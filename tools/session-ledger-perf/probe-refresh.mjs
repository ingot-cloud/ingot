import { closeSync, openSync, readFileSync, statSync, writeSync } from "node:fs";
import { performance } from "node:perf_hooks";
import { createRefresh, Outcome } from "./client.mjs";

const TIMEOUT_MS = 5_000;
const ROTATIONS = 2;

async function probe(origin, account, record) {
  let status;
  const client = createRefresh(origin, account, async (_step, url, options) => {
    const response = await fetch(url, { ...options, redirect: "error" });
    status = response.status;
    if (status !== 200) {
      await response.body?.cancel();
      throw new Outcome("http_error", status);
    }
    return { payload: await response.json() };
  });
  for (let cycle = 1; cycle <= ROTATIONS; cycle++) {
    const start = performance.now();
    status = null;
    let result = "ok";
    try {
      const { rotated } = await client.refresh(AbortSignal.timeout(TIMEOUT_MS));
      if (!rotated) throw new Outcome("refresh_not_rotated", status);
    } catch (error) {
      result = error instanceof Outcome ? error.kind : error?.name === "TimeoutError" ? "timeout" : "transport_error";
      throw error;
    } finally {
      record({ step: "oauth_refresh", cycle, status, result, elapsedMs: performance.now() - start });
    }
  }
}

try {
  if (process.argv.length !== 5) throw new Error("Arguments are required");
  const [origin, fixture, output] = process.argv.slice(2);
  const url = new URL(origin);
  if (url.protocol !== "https:" || url.origin !== origin || (statSync(fixture).mode & 0o077) !== 0) {
    throw new Error("An HTTPS origin and a private fixture are required");
  }
  const { refreshes } = JSON.parse(readFileSync(fixture, "utf8"));
  if (!Array.isArray(refreshes) || !refreshes.length || refreshes.some((account) => !account
    || ["clientId", "clientSecret", "refreshToken"].some((field) => typeof account[field] !== "string" || !account[field]))) {
    throw new Error("Disposable RT fixtures are required");
  }
  if (new Set(refreshes.map(({ refreshToken }) => refreshToken)).size !== refreshes.length) {
    throw new Error("Duplicate RT fixture");
  }
  const evidence = openSync(output, "wx", 0o600);
  let complete = 0;
  try {
    for (const [index, account] of refreshes.entries()) {
      await probe(origin, account, (result) => writeSync(evidence, JSON.stringify({ fixture: index + 1, ...result }) + "\n"));
      complete++;
    }
  } finally {
    writeSync(evidence, JSON.stringify({ type: "summary", complete, planned: refreshes.length }) + "\n");
    closeSync(evidence);
  }
} catch {
  process.stderr.write("Refresh probe failed. Use an HTTPS origin, a 0600 disposable fixture and a new evidence path.\n");
  process.exitCode = 1;
}
