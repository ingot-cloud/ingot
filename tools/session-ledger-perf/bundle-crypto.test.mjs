import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";

const frontend = process.env.INGOT_PERF_FRONTEND;
const cli = fileURLToPath(new URL("./bundle-crypto.mjs", import.meta.url));

test("a partial trust selection cannot silently select repository defaults", () => {
  const result = spawnSync(process.execPath, [cli, ".", "unused.mjs", "prod"], { encoding: "utf8" });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /FRONTEND_TRUST_JSON/);
});

test("h2 fixtures use the checked-out frontend and isolate the three template root pairs", {
  skip: !frontend && "Set INGOT_PERF_FRONTEND to a prepared ingot-admin checkout",
}, async (t) => {
  // Same Node WebCrypto environment as run.mjs. All inputs are local signed fixtures.
  Object.defineProperty(globalThis, "isSecureContext", { value: true, configurable: true });
  t.after(() => Reflect.deleteProperty(globalThis, "isSecureContext"));
  const { parse } = createRequire(resolve(frontend, "package.json"))("yaml");
  const environments = ["dev", "test", "prod"];
  const dir = mkdtempSync(join(tmpdir(), "ingot-perf-bundle-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const build = (name, ...args) => {
    const target = join(dir, name + ".mjs");
    const result = spawnSync(process.execPath, [cli, frontend, target, ...args], { encoding: "utf8" });
    return { target, ...result };
  };
  const manifests = new Map();
  const policies = new Map();
  for (const env of environments) {
    const source = new URL("../../nacos/" + env.toUpperCase() + "_GROUP/in-security-crypto.yml", import.meta.url);
    const template = parse(readFileSync(source, "utf8")).ingot.security.crypto.hybrid;
    manifests.set(env, template["key-set"]);
    const policy = join(dir, env + ".json");
    const roots = template["trusted-roots"].map((key) => Buffer.from(key, "base64url").toString("base64"));
    writeFileSync(policy, JSON.stringify({ environment: env, roots, minimumGeneration: 2 }));
    policies.set(env, policy);
  }
  const wrong = build("mismatch", "prod", policies.get("dev"));
  assert.notEqual(wrong.status, 0);
  assert.equal(existsSync(wrong.target), false);

  for (const env of ["example", ...environments]) {
    const result = env === "example" ? build(env) : build(env, env, policies.get(env));
    assert.equal(result.status, 0, result.stderr);
    const { KeyStore } = await import(pathToFileURL(result.target));
    const verify = (text) => new KeyStore({ fetcher: async () => text }).refresh();
    for (const [site, manifest] of manifests) {
      if (env === "example" || site === env) {
        assert.ok((await verify(manifest)).generation >= 2);
        const changed = manifest.replace(/(\.[^.]+\.)(.)/, (_, prefix, c) => prefix + (c === "A" ? "B" : "A"));
        assert.notEqual(changed, manifest);
        await assert.rejects(verify(changed));
      } else {
        await assert.rejects(verify(manifest));
      }
    }
  }
});
