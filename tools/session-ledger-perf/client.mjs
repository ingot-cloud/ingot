import { randomBytes } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";

const AUTH = "/api/bff/auth";
const IAM = "/api/iam/v1/me";
const IN_FLIGHT = new Set(["AUTHENTICATING", "COMMITTING", "ISSUING", "PREPARED"]);

export class Outcome extends Error {
  constructor(kind, status = null) {
    super(kind);
    this.kind = kind;
    this.status = status;
  }
}

function requireContract(condition) {
  if (!condition) throw new Outcome("unexpected_response");
}

// All paths belong to the single HTTPS origin assigned to this browser identity.
export function createBrowser(origin, account, version, crypto, transport, protocol = "h2") {
  requireContract(protocol === "h2" || (version === "A" && protocol === "h1"));
  const jar = new Map();
  const fingerprint = randomBytes(32).toString("hex");
  let csrf;
  let identity;
  let memberId;
  const slug = `${AUTH}/${account.entry}`;
  const tokenHeader = "X-CSRF-Token";
  const contextHeader = "In-Bff-Context-Version";

  function receiveCookies(headers) {
    for (const cookie of headers.getSetCookie()) {
      const [pair, ...attrs] = cookie.split(";");
      const separator = pair.indexOf("=");
      if (separator === -1) continue;
      const name = pair.slice(0, separator);
      if (!name.startsWith("__Host-IN_")) continue;
      const age = attrs.find((s) => /^\s*max-age=/i.test(s));
      const expires = attrs.find((s) => /^\s*expires=/i.test(s));
      const expiresAt = age ? Date.now() + Number(age.split("=")[1]) * 1000
        : expires ? Date.parse(expires.slice(expires.indexOf("=") + 1)) : Infinity;
      if (expiresAt <= Date.now()) jar.delete(name);
      else jar.set(name, { pair, expiresAt });
    }
  }

  function cookieHeader() {
    const now = Date.now();
    return [...jar.values()].filter(({ expiresAt }) => expiresAt > now).map(({ pair }) => pair).join("; ");
  }

  async function call(step, path, signal, options = {}) {
    const headers = {
      accept: "application/json",
      referer: `${origin}/`,
      "user-agent": "IngotLedgerPerf/1.0",
      "in-ca-sig": fingerprint,
      cookie: options.cookies ?? cookieHeader(),
      ...options.headers,
    };
    if (options.method) headers.origin = origin;
    const rawBody = options.body instanceof ArrayBuffer || ArrayBuffer.isView(options.body);
    if (options.body !== undefined && !rawBody) headers["content-type"] = "application/json";
    if (csrf) headers[tokenHeader] = csrf;
    if (identity?.contextVersion && (account.entry === "tenant" || step === "logout")) {
      headers[contextHeader] = identity.contextVersion;
    }
    const { payload, response } = await transport(step, origin + path, {
      method: options.method ?? "GET",
      headers,
      body: options.body === undefined ? undefined : rawBody ? options.body : JSON.stringify(options.body),
      signal,
    }, { expectedStatus: options.expectedStatus, envelope: true, decode: options.decode });
    if (options.cookies === undefined) receiveCookies(response.headers);
    return payload?.data;
  }

  let keySignal;
  let keyset;
  // Only record metadata returned by the shared package after signature verification.
  class MeasuredKeyStore extends crypto.KeyStore {
    async refresh() {
      const start = performance.now();
      const active = await super.refresh();
      requireContract(Number.isSafeInteger(active.generation) && active.generation > 0
        && ["RSA_AES256GCM", "SM2_SM4GCM"].includes(active.suite));
      keyset = { generation: active.generation, suite: active.suite, refreshMs: performance.now() - start };
      return active;
    }
  }
  const keyStore = protocol === "h1"
    ? new crypto.KeyStore(() => call("public_key", "/api/crypto/public-keys", keySignal))
    : new MeasuredKeyStore({
        fetcher: async () => {
          // The active key fetch is scoped to this operation, including its timeout and counters.
          const { payload } = await transport("public_key", `${origin}/api/crypto/public-keys`, {
            method: "GET",
            headers: { accept: "application/jose", referer: `${origin}/`, "user-agent": "IngotLedgerPerf/1.0" },
            signal: keySignal,
          });
          requireContract(typeof payload === "string" && payload.length > 0);
          return payload;
        },
      });

  async function submitLogin(credentials, signal) {
    const path = `${slug}/login`;
    keySignal = signal;
    // The pre-ledger baseline is selected before login, never by retrying a failed h2 request.
    if (protocol === "h1") {
      const session = await crypto.createEnvelopeSession(keyStore);
      const body = await crypto.encryptRequestContent(credentials, { mode: "whole" }, session.context);
      return call("login_submit", path, signal, { method: "POST", body, headers: session.headers });
    }
    const session = await crypto.createEnvelope(keyStore, {
      method: "POST", gatewayPath: path.replace(/^\/api/, ""), rawQuery: "", bffContextVersion: "",
      plaintext: new TextEncoder().encode(JSON.stringify(credentials)),
    }, true);
    requireContract(keyset && keyset.suite === session.context.suite);
    return call("login_submit", path, signal, {
      method: "POST", body: session.body, headers: session.headers,
      async decode(response, wire) {
        const headers = response.headers;
        const kid = headers.get("in-crypto-kv");
        requireContract(wire instanceof Uint8Array && headers.get("in-crypto-md") === "h2"
          && kid === session.context.kid && !headers.has("in-crypto-al") && !headers.has("in-crypto-en"));
        try {
          const plain = await crypto.openEnvelope(session.context, {
            status: response.status, kid, hint: headers.get("in-crypto-nh") ?? "", wire,
          });
          return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(plain));
        } catch {
          throw new Outcome("unauthenticated_response", response.status);
        }
      },
    });
  }

  async function issueCsrf(signal) {
    const result = await call("csrf", `${AUTH}/csrf`, signal, { method: "POST", body: {} });
    requireContract(typeof result?.csrfToken === "string" && result.csrfToken);
    csrf = result.csrfToken;
  }

  async function me(signal) {
    const result = await call("me", `${AUTH}/me`, signal);
    requireContract(result?.domain === account.entry.toUpperCase()
      && result.appId === `${account.entry}-admin`
      && typeof result.userId !== "undefined"
      && (version === "A" || Boolean(result.contextVersion)));
    return result;
  }

  async function readBootstrap(expectedTenant, signal) {
    const result = await call("bootstrap", `${IAM}/bootstrap`, signal);
    requireContract(result?.context?.accountId === account.accountId
      && result.context.domain === account.entry.toUpperCase()
      && (result.context.tenantId ?? null) === expectedTenant
      && typeof result.context.memberId === "string" && result.context.memberId.length > 0);
    memberId = result.context.memberId;
  }

  async function completed(path, signal) {
    for (let attempt = 0; attempt < 15; attempt++) {
      if (attempt) await sleep(1000, undefined, { signal });
      const result = await call("confirm", path, signal);
      if (result?.stage === "COMPLETED") {
        if (result.sessionEstablished) return;
        await call("resume", `${path}/resume`, signal, { method: "POST", body: {} });
        const resumed = await call("confirm", path, signal);
        requireContract(resumed?.stage === "COMPLETED" && resumed.sessionEstablished);
        return;
      }
      requireContract(IN_FLIGHT.has(result?.stage));
    }
    throw new Outcome("confirmation_timeout");
  }

  return {
    entry: account.entry,
    canSwitch: account.tenants.length >= 2,
    loginKeyset: () => keyset,

    async login(signal) {
      keyset = undefined;
      await issueCsrf(signal);
      const tx = await call("login_prepare", `${slug}/transactions`, signal, { method: "POST", body: {} });
      requireContract(typeof tx?.transactionId === "string" && tx.transactionId);
      const result = await submitLogin({
        username: account.username, password: account.password, transactionId: tx.transactionId,
      }, signal);
      if (result?.stage === "SELECT_TENANT") {
        const tenantId = account.tenants[0];
        requireContract(result.allows?.some((tenant) => tenant.id === tenantId));
        await call("login_select", `${AUTH}/tenant/select`, signal, {
          method: "POST", body: { transactionId: tx.transactionId, tenantId },
        });
      } else {
        requireContract(result?.stage === "COMPLETED");
      }
      await completed(`${slug}/transactions/${encodeURIComponent(tx.transactionId)}`, signal);
      identity = await me(signal);
      const tenantId = identity.tenantId ?? null;
      requireContract(account.entry === "platform" ? tenantId === null : tenantId === account.tenants[0]);
      await readBootstrap(tenantId, signal);
    },

    async profile(signal) {
      const result = await call("profile", `${IAM}/profile`, signal);
      requireContract(result?.accountId === account.accountId && result.member?.memberId === memberId);
    },

    async switch(signal, measuredStart) {
      const candidates = await call("switch_candidates", `${AUTH}/tenant/organizations/query`, signal, {
        method: "POST", body: { page: 1, pageSize: 20 },
      });
      const expected = account.tenants.find((tenant) => tenant !== identity.tenantId);
      requireContract(expected && candidates?.records?.some((tenant) => tenant.id === expected));
      await issueCsrf(signal);
      measuredStart();
      const tx = await call("switch_prepare", `${AUTH}/tenant/switch-transactions`, signal, {
        method: "POST", body: { tenantId: expected },
      });
      requireContract(typeof tx?.transactionId === "string" && tx.tenantId === expected && tx.stage === "PREPARED");
      const path = `${AUTH}/tenant/switch-transactions/${encodeURIComponent(tx.transactionId)}`;
      await call("switch_commit", `${path}/commit`, signal, { method: "POST", body: {} });
      await completed(path, signal);
      const result = await me(signal);
      requireContract(result.tenantId === expected && result.contextVersion === tx.transactionId);
      identity = result;
      await readBootstrap(expected, signal);
    },

    async logout(signal) {
      const oldCookies = cookieHeader();
      await issueCsrf(signal);
      await call("logout", `${AUTH}/logout`, signal, { method: "DELETE" });
      await call("logout_confirm", `${AUTH}/me`, signal, { cookies: oldCookies, expectedStatus: 401 });
      identity = null;
      memberId = null;
      jar.clear();
      csrf = null;
    },
  };
}

export function createRefresh(origin, account, transport) {
  let refreshToken = account.refreshToken;
  const authorization = "Basic " + Buffer.from(
    `${encodeURIComponent(account.clientId)}:${encodeURIComponent(account.clientSecret)}`,
  ).toString("base64");
  return {
    entry: "auth",
    async refresh(signal) {
      const body = new URLSearchParams({ grant_type: "refresh_token", refresh_token: refreshToken });
      const { payload } = await transport("oauth_refresh", `${origin}/oauth2/token`, {
        method: "POST",
        headers: { authorization, "content-type": "application/x-www-form-urlencoded", accept: "application/json" },
        body,
        signal,
      });
      if (payload?.code !== undefined && payload.code !== "S0200") throw new Outcome("business_error");
      const access = payload?.code === "S0200" ? payload.data?.accessToken : payload?.access_token;
      const next = payload?.code === "S0200" ? payload.data?.refreshToken : payload?.refresh_token;
      requireContract(typeof access === "string" && access && typeof next === "string" && next);
      const rotated = next !== refreshToken;
      refreshToken = next;
      return { rotated };
    },
  };
}
