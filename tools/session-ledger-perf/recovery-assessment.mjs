const RECOVERY_CASES = {
  burst: { seconds: 300, repetitions: 3 },
  refresh: { seconds: 240, repetitions: 1 },
  cold: { seconds: 300, repetitions: 3 },
};
const STEP_SECONDS = 5;
const MAX_SKEW_MS = 750;
const isDigest = (value) => typeof value === "string" && /^[a-f0-9]{64}$/.test(value);
const isCount = (value) => Number.isSafeInteger(value) && value >= 0;

function aligned(sample, atMs) {
  return sample?.status === "ok" && Number.isSafeInteger(sample.sampledAtMs)
    && Math.abs(sample.sampledAtMs - atMs) <= MAX_SKEW_MS;
}

function groupView(row, aliases, atMs) {
  const views = aliases.map((alias) => row?.mysqlState?.[alias]);
  if (views.some((view) => !aligned(view, atMs) || !isDigest(view.memberRef)
    || typeof view.readOnly !== "boolean" || typeof view.superReadOnly !== "boolean"
    || !Array.isArray(view.members) || !view.members.every((member) =>
      isDigest(member?.memberRef) && typeof member.role === "string" && typeof member.state === "string"))) {
    return { status: "pending" };
  }
  const refs = views.map((view) => view.memberRef);
  if (new Set(refs).size !== aliases.length) return { status: "pending" };
  const primary = views[0].members.find((member) => member.role === "PRIMARY")?.memberRef;
  const agreed = views.every((view) => view.members.length === refs.length
    && new Set(view.members.map((member) => member.memberRef)).size === refs.length
    && view.members.every((member) => refs.includes(member.memberRef) && member.state === "ONLINE"
      && member.role === (member.memberRef === primary ? "PRIMARY" : "SECONDARY"))
    && (view.readOnly || view.superReadOnly) === (view.memberRef !== primary));
  return agreed && primary ? { status: "pass", primary, roster: refs.sort().join(",") } : { status: "fail" };
}

export function recoveryEvidence(telemetry, client) {
  const pending = { status: "pending" };
  const aliases = telemetry?.mysqlNodes;
  const rows = telemetry?.resources;
  if (!Array.isArray(aliases) || aliases.length !== 3 || new Set(aliases).size !== 3
    || !Array.isArray(rows) || !rows.every((row) => isCount(row?.offsetSeconds))
    || new Set(rows.map((row) => row.offsetSeconds)).size !== rows.length) {
    return { recoveryTopology: pending, recoveryIdentities: pending };
  }
  const byOffset = new Map(rows.map((row) => [row.offsetSeconds, row]));
  let incomplete = false;
  let roster;
  let finalPrimary;
  for (let offset = 0; offset <= client.windowSeconds; offset += STEP_SECONDS) {
    const view = groupView(byOffset.get(offset), aliases, client.startsAtMs + offset * 1000);
    if (view.status === "fail" || (view.roster && roster && view.roster !== roster)) {
      return { recoveryTopology: { status: "fail", offsetSeconds: offset }, recoveryIdentities: pending };
    }
    if (view.status === "pending") incomplete = true;
    roster ??= view.roster;
    if (offset === client.windowSeconds) finalPrimary = view.primary;
  }
  const atMs = client.startsAtMs + client.windowSeconds * 1000;
  const end = byOffset.get(client.windowSeconds)?.recoveryIdentities;
  const counts = [end?.blockedScopes, end?.preparedAuthMutations, end?.pendingIamMutations];
  const identities = aligned(end, atMs) && finalPrimary && end.memberRef === finalPrimary
    && ["PREPARE", "REQUIRED"].includes(end.mode) && counts.every(isCount)
    ? { status: end.mode === "REQUIRED" && counts.every((value) => value === 0) ? "pass" : "fail",
      mode: end.mode, blockedScopes: counts[0], preparedAuthMutations: counts[1], pendingIamMutations: counts[2] }
    : pending;
  return { recoveryTopology: { status: incomplete ? "pending" : "pass" }, recoveryIdentities: identities };
}

function sequence(recovery, pressure) {
  const rule = RECOVERY_CASES[recovery.scenario];
  const original = recovery.sourceWindow;
  return Boolean(rule && original && original.windowSeconds >= rule.seconds
    && pressure?.kind === recovery.scenario && pressure.fullWindow
    && pressure.checks.traffic.status === "pass" && pressure.runId === recovery.runId
    && (pressure.kind !== "refresh" || pressure.checks.concentratedRefreshPool?.status === "pass")
    && recovery.environmentSha256 && pressure.environmentSha256 === recovery.environmentSha256
    && pressure.startsAtMs + pressure.windowSeconds * 1000 === original.startsAtMs);
}

export function assessRecoveries(windows, definitions) {
  const results = Object.fromEntries(Object.keys(RECOVERY_CASES).map((kind) => [kind, []]));
  for (const { id, after } of definitions) {
    const recovery = windows[id];
    if (recovery.kind !== "recovery" || !Object.hasOwn(results, recovery.scenario)) continue;
    const linked = typeof after === "string" && sequence(recovery, windows[after]);
    const { client, target, traffic, workload, browserErrors, authErrors, resource, recoveryTopology, recoveryIdentities } = recovery.checks;
    const checks = [client, target, traffic, workload, browserErrors, authErrors, resource, recoveryTopology, recoveryIdentities];
    const status = !linked ? "pending" : checks.some((item) => item?.status === "fail") ? "fail"
      : checks.every((item) => item?.status === "pass") ? "pass" : "pending";
    recovery.checks.recoverySequence = { status: linked ? "pass" : "pending", after: after ?? null };
    recovery.recoveryStatus = status;
    results[recovery.scenario].push({ status, runId: recovery.runId, start: windows[after]?.startsAtMs,
      end: recovery.startsAtMs + recovery.windowSeconds * 1000, environment: recovery.environmentSha256 });
  }
  return Object.fromEntries(Object.entries(results).map(([kind, cycles]) => {
    const required = RECOVERY_CASES[kind].repetitions;
    const successes = cycles.filter((cycle) => cycle.status === "pass").sort((left, right) => left.start - right.start);
    const passed = successes.length;
    const separate = successes.every((cycle, index) => index === 0
      || (successes[index - 1].end <= cycle.start && successes[0].environment === cycle.environment));
    const coldStarts = kind !== "cold" || new Set(successes.map(({ runId }) => runId)).size === passed;
    const status = cycles.some((cycle) => cycle.status === "fail") ? "fail"
      : separate && coldStarts && passed >= required && passed === cycles.length ? "pass" : "pending";
    return [kind, { status, required, passed, windows: cycles.length }];
  }));
}
