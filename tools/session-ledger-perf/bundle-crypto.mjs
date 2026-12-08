import { realpathSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const [checkout, destination] = process.argv.slice(2);
if (!checkout || !destination) {
  process.stderr.write("Usage: node bundle-crypto.mjs COMMITTED_FRONTEND_CHECKOUT NEW_CRYPTO_MJS\n");
  process.exitCode = 1;
} else {
  const root = realpathSync(checkout);
  const requireFromCheckout = createRequire(join(root, "package.json"));
  const { build } = await import(pathToFileURL(requireFromCheckout.resolve("vite")));
  const output = await build({
    root,
    configFile: false,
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
