import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const DAY = 86400;
const GIB = 2 ** 30;

function positive(value) {
  return Number.isFinite(value) && value > 0;
}

// One physical copy per GR member. Workers share the queue on the primary.
export function projectCapacity(snapshot, rates, freeFraction, workers, outboxBatches = 1) {
  const { type, dataBytes, indexBytes, physicalRows } = snapshot;
  if (type !== "outbox_capacity" || !Number.isSafeInteger(physicalRows) || physicalRows < 1
      || !Number.isSafeInteger(dataBytes) || dataBytes < 1
      || !Number.isSafeInteger(indexBytes) || indexBytes < 0
      || !Number.isSafeInteger(dataBytes + indexBytes)) throw new Error("Expected a non-empty MySQL outbox snapshot");
  if (!Array.isArray(rates) || !rates.length || !rates.every(positive)
      || !Number.isFinite(freeFraction) || freeFraction < 0 || freeFraction >= 1
      || !Number.isInteger(outboxBatches) || outboxBatches < 1 || outboxBatches > 10
      || !Array.isArray(workers) || !workers.length
      || !workers.every((n) => Number.isSafeInteger(n) && n > 0 && Number.isSafeInteger(n * 144000 * outboxBatches))) {
    throw new Error("Invalid rate, free fraction, worker count or outbox batch limit");
  }
  const bytesPerRow = (dataBytes + indexBytes) / physicalRows;
  const scenarios = rates.map((perSecond) => {
    const daily = perSecond * DAY;
    const annualRows = Math.ceil(daily * 365);
    const memberGiB = annualRows * bytesPerRow / GIB;
    const provisionedGiB = memberGiB / (1 - freeFraction);
    if (!Number.isSafeInteger(annualRows) || !positive(provisionedGiB)) throw new Error("Invalid projection");
    return {
      perSecond, annualRows, memberGiB, provisionedGiB,
      // Optimistic upper bound. Each batch scans at most 100 rows and all share one time budget.
      cleanup: workers.map((instances) => {
        const maxDailyDeletes = instances * outboxBatches * 100 * 1440;
        return { instances, maxDailyDeletes, minimumDailyBacklogGrowth: Math.max(0, daily - maxDailyDeletes) };
      }),
    };
  });
  return { scope: "simulation_outbox_only", bytesPerRow, freeFraction, outboxBatches, scenarios };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [, , snapshot, plan] = process.argv;
    if (process.argv.length !== 4) throw new Error();
    const { rates, freeFraction, workers, outboxBatches } = JSON.parse(readFileSync(plan, "utf8"));
    const result = projectCapacity(JSON.parse(readFileSync(snapshot, "utf8")), rates, freeFraction, workers, outboxBatches);
    process.stdout.write(JSON.stringify(result, null, 2) + "\n");
  } catch {
    process.stderr.write("Expected capacity.mjs NONEMPTY_SNAPSHOT_JSON PLAN_JSON with rates, freeFraction and workers\n");
    process.exitCode = 1;
  }
}
