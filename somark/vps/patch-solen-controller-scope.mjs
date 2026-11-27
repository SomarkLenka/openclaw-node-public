#!/usr/bin/env node
// Adds a topic scope to Solen's phone controller: chosen apps only reach Jagan for chosen topics.
// Usage: node patch-solen-controller-scope.mjs <in.mjs> <out.mjs>
// Fails (exit 1) without writing if any anchor is missing or ambiguous.
import { readFileSync, writeFileSync } from "node:fs";

const [input, output] = process.argv.slice(2);
if (!input || !output) { console.error("usage: patch <in> <out>"); process.exit(2); }
let src = readFileSync(input, "utf8");
if (src.includes("// ---------- Notification scope ----------")) { console.error("already patched"); process.exit(1); }

function replaceOnce(label, anchor, replacement) {
  const count = src.split(anchor).length - 1;
  if (count !== 1) { console.error(`anchor ${label}: found ${count} times`); process.exit(1); }
  src = src.replace(anchor, () => replacement);
}

// 1. Scope file, defaults and matching.
replaceOnce("scope functions",
  `function silentLog(entry) {`,
  `// ---------- Notification scope ----------
// Jagan (Nov 27 2026): Claude app notifications only reach him for these projects; everything else (e.g. other
// clients' work) is cleared from the phone and kept out of alerts, digests, PHONE_STATE.md and the log's details.
// Edit notification-scope.json in Solen's workspace to change it; names match case- and spacing-insensitively.
const scopePath = join(workspace, "notification-scope.json");
const defaultScope = {
  packages: {
    "com.anthropic.claude": { allowTopics: ["infoquest", "steelkraft", "openclaw", "corpocode", "somark"] },
  },
};

function normalizeTopic(value) {
  return String(value ?? "").toLowerCase().replace(/[^a-z0-9]/g, "");
}

function loadScope(state) {
  let parsed = defaultScope;
  let lastError = null;
  if (existsSync(scopePath)) {
    try {
      parsed = JSON.parse(readFileSync(scopePath, "utf8"));
    } catch (error) {
      lastError = compact(\`notification-scope.json unreadable, using defaults: \${error?.message}\`, 160);
      parsed = defaultScope;
    }
  } else {
    try {
      writeFileSync(scopePath, \`\${JSON.stringify(defaultScope, null, 2)}\\n\`, { encoding: "utf8", mode: 0o644 });
    } catch (error) {
      lastError = compact(\`notification-scope.json not written: \${error?.message}\`, 160);
    }
  }
  const scope = new Map();
  for (const [packageName, rule] of Object.entries(parsed?.packages || {})) {
    const topics = (Array.isArray(rule?.allowTopics) ? rule.allowTopics : []).map(normalizeTopic).filter(Boolean);
    scope.set(String(packageName).trim().toLowerCase(), topics);
  }
  state.scope = { packages: scope.size, lastError };
  return scope;
}

export function outOfScope(notification, scope) {
  const topics = scope.get(String(notification?.packageName || "").trim().toLowerCase());
  if (!topics) return false;
  const visible = normalizeTopic([notification.title, notification.text, notification.subText, notification.bigText].filter(Boolean).join(" "));
  return !topics.some((topic) => visible.includes(topic));
}

function silentLog(entry) {`);

// 2. Load it each tick.
replaceOnce("load scope",
  `  const interests = loadInterests(state);\n`,
  `  const interests = loadInterests(state);\n  const scope = loadScope(state);\n`);

// 3. Out-of-scope notifications are cleared before any classification, once per version.
replaceOnce("scope gate",
  `    if (!key) continue;
    const id = hash(key);
    const fingerprint = notificationFingerprint(notification);
    const prior = state.items[id];
`,
  `    if (!key) continue;
    const id = hash(key);
    const fingerprint = notificationFingerprint(notification);
    const prior = state.items[id];
    if (outOfScope(notification, scope)) {
      if (prior?.status === "muted" && prior.fingerprint === fingerprint) continue;
      if (notification.somarkHeld === true) {
        await releaseHeld(key, "drop");
      } else {
        try {
          await dismissNotification(key);
        } catch (error) {
          opLog("scope_dismiss_failed", { error: compact(error?.message, 160) });
        }
      }
      const mutedAt = new Date().toISOString();
      state.items[id] = { id, packageName: compact(notification.packageName, 160), status: "muted", fingerprint, firstSeenAt: prior?.firstSeenAt || mutedAt, updatedAt: mutedAt, nextApiAttemptAt: null };
      state.totals.muted = (state.totals.muted || 0) + 1;
      silentLog({ packageName: compact(notification.packageName, 160), status: "muted", guard: "out-of-scope" });
      continue;
    }
`);

// 4. Muted records age out like dismissed ones.
replaceOnce("prune muted",
  `if ((item.status === "removed" || item.status === "dismissed") && Date.parse(item.updatedAt) < cutoff) delete state.items[id];`,
  `if ((item.status === "removed" || item.status === "dismissed" || item.status === "muted") && Date.parse(item.updatedAt) < cutoff) delete state.items[id];`);

writeFileSync(output, src);
console.log(JSON.stringify({ patched: output, bytes: src.length }));
