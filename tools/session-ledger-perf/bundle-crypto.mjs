import { readFileSync, realpathSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

// Use the candidate checkout's release validator. The baseline h1 checkout predates it.
async function siteTrust(root, environment, file) {
  const { trustInput } = await import(pathToFileURL(join(root, "scripts/release/profile.mjs")));
  const policy = JSON.parse(readFileSync(file, "utf8"));
  const marker = trustInput(policy, environment);
  const source = join(root, "packages/shared/src/crypto/trust.ts").replaceAll("\\", "/");
  let loaded = false;
  return {
    name: "ingot-perf-site-trust",
    enforce: "pre",
    load(id) {
      if (id !== source) return;
      loaded = true;
      return [
        "const [, , minimum, ...roots] = " + JSON.stringify(marker) + '.split(":");',
        "export const MIN_GENERATION = Number(minimum);",
        "export const BUILTIN_ROOT_SPKIS = roots;",
      ].join("\n");
    },
    buildEnd(error) {
      if (!error && !loaded) throw new Error("Candidate did not load the configured h2 trust module");
    },
  };
}

const [checkout, destination, environment, policy] = process.argv.slice(2);
const explicit = process.argv.length === 6 && ["dev", "test", "prod"].includes(environment) && policy;
if (!checkout || !destination || (process.argv.length !== 4 && !explicit)) {
  process.stderr.write("Usage: node bundle-crypto.mjs COMMITTED_FRONTEND_CHECKOUT NEW_CRYPTO_MJS [dev|test|prod FRONTEND_TRUST_JSON]\n");
  process.exitCode = 1;
} else {
  const root = realpathSync(checkout);
  const requireFromCheckout = createRequire(join(root, "package.json"));
  const { build } = await import(pathToFileURL(requireFromCheckout.resolve("vite")));
  const output = await build({
    root,
    configFile: false,
    plugins: explicit ? [await siteTrust(root, environment, policy)] : [],
    logLevel: "warn",
    build: {
      target: "node22",
      write: false,
      minify: false,
      lib: {
        entry: join(root, "packages/shared/src/crypto/index.ts"),
        formats: ["es"],
        fileName: () => "crypto.mjs",
      },
      rollupOptions: { output: { inlineDynamicImports: true } },
    },
  });
  const builds = Array.isArray(output) ? output : [output];
  const chunks = builds.flatMap((item) => item.output);
  if (chunks.length !== 1 || chunks[0].type !== "chunk") throw new Error("Expected one crypto module");
  writeFileSync(resolve(destination), chunks[0].code, { mode: 0o600, flag: "wx" });
}
