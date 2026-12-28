import assert from "node:assert/strict";
import { test } from "node:test";
import { projectCapacity } from "./capacity.mjs";

const snapshot = { type: "outbox_capacity", physicalRows: 4, dataBytes: 3072, indexBytes: 1024, currentRows: 3 };

test("disk estimate includes indexes on every physical row and keeps free space on each member", () => {
  const output = projectCapacity(snapshot, [1, 5], 0.25, [2, 3]);
  assert.equal(output.scope, "simulation_outbox_only");
  assert.equal(output.bytesPerRow, 1024);
  const [one, five] = output.scenarios;
  assert.equal(one.annualRows, 31_536_000);
  assert.equal(one.memberGiB, one.annualRows * 1024 / 2 ** 30);
  assert.equal(one.provisionedGiB * 0.75, one.memberGiB);
  assert.deepEqual(five.cleanup.map((x) => x.minimumDailyBacklogGrowth), [144000, 0]);
});

test("unmeasured size and invalid assumptions fail without a projection", () => {
  for (const bad of [{ type: "outbox" }, { physicalRows: 0 }, { indexBytes: -1 }, { dataBytes: null }]) {
    assert.throws(() => projectCapacity({ ...snapshot, ...bad }, [1], 0.25, [1]));
  }
  for (const args of [[[], 0.2, [1]], [[-1], 0, [1]], [[1], 1, [2]], [[1], -1, [3]], [[1], 0, [1.5]]]) {
    assert.throws(() => projectCapacity(snapshot, ...args));
  }
});

test("optional bounded batches change only the ideal cleanup ceiling", () => {
  const single = projectCapacity(snapshot, [5, 10, 20], 0.30, [2, 3]);
  const extra = projectCapacity(snapshot, [5, 10, 20], 0.30, [2, 3], 6);
  assert.equal(single.outboxBatches, 1);
  assert.equal(extra.outboxBatches, 6);
  for (const [i, scenario] of extra.scenarios.entries()) {
    assert.equal(scenario.provisionedGiB, single.scenarios[i].provisionedGiB);
    assert.deepEqual(scenario.cleanup.map((x) => x.maxDailyDeletes), [1_728_000, 2_592_000]);
  }
  assert.equal(projectCapacity(snapshot, [20], 0.30, [1], 10).scenarios[0].cleanup[0].minimumDailyBacklogGrowth, 288_000);
  for (const value of [0, -1, 11, 2.5, null, true, "2"]) {
    assert.throws(() => projectCapacity(snapshot, [1], 0.30, [2], value));
  }
  assert.throws(() => projectCapacity(snapshot, [1], 0.30, [10_000_000_000], 10));
});
