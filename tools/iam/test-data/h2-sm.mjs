// 国密运算复用前端 h2 模块。密钥和明文仅经父子进程的匿名管道传递。
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const crypto = await import(pathToFileURL(process.env.INGOT_H2_CRYPTO_MODULE));
const input = JSON.parse(readFileSync(0, "utf8"));
const decode = (value) => new Uint8Array(Buffer.from(value, "base64"));
const encode = (value) => Buffer.from(value).toString("base64");
const cek = decode(input.cek);
const nonce = decode(input.nonce);
const { kid } = input;
const suite = crypto.SUITE_SM;

if (input.operation === "seal") {
  const wrappedKey = await crypto.wrapSm2Cek(decode(input.point), cek);
  const context = crypto.buildRequestContext({ ...input.binding, suite, kid, nonce, wrappedKey });
  const key = await crypto.deriveContentKey(suite, cek, kid, nonce, "req");
  const wire = await crypto.sealContent(suite, key, decode(input.iv), context, decode(input.plaintext));
  process.stdout.write(JSON.stringify([wrappedKey, context, wire].map(encode)));
} else if (input.operation === "open") {
  const plain = await crypto.openResponseWire(
    suite, cek, kid, nonce, decode(input.context), input.status, kid, input.hint, decode(input.wire),
  );
  process.stdout.write(JSON.stringify([encode(plain)]));
} else {
  throw new Error("Unknown h2 operation");
}
