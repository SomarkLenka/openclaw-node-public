#!/usr/bin/env node
// Applies the Somark changes to solen-phone-controller.mjs by exact anchors.
// Usage: node patch-solen-controller-somark.mjs <in.mjs> <out.mjs>
// Fails (exit 1) without writing if any anchor is missing or ambiguous.
import { readFileSync, writeFileSync } from "node:fs";

const [input, output] = process.argv.slice(2);
if (!input || !output) { console.error("usage: patch <in> <out>"); process.exit(2); }
let src = readFileSync(input, "utf8");
if (src.includes("// ---------- Somark phone app ----------")) { console.error("already patched"); process.exit(1); }

function replaceOnce(label, anchor, replacement) {
  const count = src.split(anchor).length - 1;
  if (count !== 1) { console.error(`anchor ${label}: found ${count} times`); process.exit(1); }
  src = src.replace(anchor, () => replacement);
}

// 1. Node id can be overridden once the Somark app is paired (it gets a new device identity).
replaceOnce("nodeId",
  `const nodeId = "7f4d295e6ba7cce072f46c81c4489b47dec9dd8c4f365899750ab992ce9a1a6e";`,
  `const nodeId = process.env.SOLEN_PHONE_NODE_ID?.trim() || "7f4d295e6ba7cce072f46c81c4489b47dec9dd8c4f365899750ab992ce9a1a6e";`);

// 2. Somark settings and in-memory state.
replaceOnce("constants",
  `const batteryRearmPercent = 95;`,
  `const batteryRearmPercent = 95;

// ---------- Somark phone app ----------
// When the phone runs the Somark app (the OpenClaw node fork), Solen keeps its dismiss rules there for instant
// on-phone dismissal, holds unvetted notifications out of sight until judged (the gate), and posts its alerts in
// per-type styles. Detected per connection; the stock app keeps the old behaviour.
const somarkRecheckMs = 10 * 60_000;
const somarkRulesResyncMs = 6 * 3600_000;
const somarkGateHoldMs = 30_000;
const somark = { available: false, checkedAt: 0, rulesPushedHash: null, rulesPushedAt: 0, gateEnabled: null, lastError: null };`);

// 3. Styled pushes (only sent to the Somark app; the stock app ignores nothing it does not know, but stay safe).
replaceOnce("pushToPhone",
  `async function pushToPhone(title, body, priority) {
  await gatewayCall(
    "node.invoke",
    { nodeId, command: "system.notify", params: { title, body, priority }, idempotencyKey: randomUUID(), timeoutMs: 15_000 },`,
  `async function pushToPhone(title, body, priority, style) {
  const params = { title, body, priority };
  if (style && somark.available) params.style = style;
  await gatewayCall(
    "node.invoke",
    { nodeId, command: "system.notify", params, idempotencyKey: randomUUID(), timeoutMs: 15_000 },`);
replaceOnce("flush push",
  `await pushToPhone(item.push.title, item.push.body, item.push.priority);`,
  `await pushToPhone(item.push.title, item.push.body, item.push.priority, item.push.style);`);
replaceOnce("urgent style",
  `push: { title: \`Solen · Urgent: \${entry.app}\`, body: entry.summary, priority: "timeSensitive" },`,
  `push: { title: \`Solen · Urgent: \${entry.app}\`, body: entry.summary, priority: "timeSensitive", style: "important" },`);
replaceOnce("delivery style",
  `priority: ["arriving", "driver_arrived", "failed"].includes(entry.deliveryStage) ? "timeSensitive" : "active" },`,
  `priority: ["arriving", "driver_arrived", "failed"].includes(entry.deliveryStage) ? "timeSensitive" : "active", style: "delivery" },`);
replaceOnce("battery style",
  `push: { title: "Solen · Phone charged", body: "Your phone is at 100%.", priority: "active" },`,
  `push: { title: "Solen · Phone charged", body: "Your phone is at 100%.", priority: "active", style: "update" },`);

// 4. Digest push carries the details, one line each, for the expanded Digest style.
replaceOnce("digest body",
  `  const pushBody = [
    interesting.length ? \`\${interesting.length} matching your interests\` : null,
    tracked.length ? \`\${tracked.length} tracked\` : null,
    dismissed.length ? \`\${dismissed.length} dismissed\` : null,
  ].filter(Boolean).join(" · ");`,
  `  const pushSummary = [
    interesting.length ? \`\${interesting.length} matching your interests\` : null,
    tracked.length ? \`\${tracked.length} tracked\` : null,
    dismissed.length ? \`\${dismissed.length} dismissed\` : null,
  ].filter(Boolean).join(" · ");
  const pushDetails = [
    ...interesting.map((entry) => \`★ \${entry.app}: \${compact(entry.summary, 140)}\`),
    ...live.map((item) => \`▸ \${item}\`),
    ...tracked.map((entry) => \`• \${entry.app}: \${compact(entry.summary, 140)}\`),
  ];
  if (dismissed.length) {
    const counts = new Map();
    for (const entry of dismissed) counts.set(entry.app, (counts.get(entry.app) || 0) + 1);
    pushDetails.push(\`Cleared: \${[...counts.entries()].sort((a, b) => b[1] - a[1]).map(([app, count]) => \`\${app} \${count}\`).join(", ")}\`);
  }
  const pushBody = [pushSummary, ...pushDetails.slice(0, 12)].join("\\n").slice(0, 1800);`);
replaceOnce("digest style",
  `push: { title: "Solen · Notification digest", body: pushBody, priority: interesting.length ? "active" : "passive" },`,
  `push: { title: "Solen · Notification digest", body: pushBody, priority: interesting.length ? "active" : "passive", style: "digest" },`);

// 5. Gate verdicts for held notifications.
replaceOnce("record verdict",
  `  if (status === "tracked") state.totals.tracked += 1;
  if (status === "retained") state.totals.retained += 1;`,
  `  // Somark gate: a held notification is out of sight until Solen answers. Whatever was not dismissed comes back,
  // as Important when it is urgent. Live delivery/ride ticks dismissed above stay gone.
  if (notification.somarkHeld === true && status !== "dismissed" && !(status === "tracked" && guard.ok)) {
    await releaseHeld(notification.key, isUrgent(notification, decision) ? "important" : "show");
  }
  if (status === "tracked") state.totals.tracked += 1;
  if (status === "retained") state.totals.retained += 1;`);
replaceOnce("item urgent",
  `guardOutcome: guard.reason, fingerprint, firstSeenAt`,
  `guardOutcome: guard.reason, urgent: isUrgent(notification, decision), fingerprint, firstSeenAt`);
replaceOnce("repeat verdict",
  `    if (prior?.fingerprint === fingerprint && ["retained", "tracked", "dismissed"].includes(prior.status)) continue;`,
  `    if (prior?.fingerprint === fingerprint && ["retained", "tracked", "dismissed"].includes(prior.status)) {
      // An unchanged repost of something already judged: answer a hold with the same verdict, quietly.
      if (notification.somarkHeld === true) await releaseHeld(key, prior.status === "dismissed" ? "drop" : "show");
      continue;
    }`);
replaceOnce("api failure verdict",
  `      silentLog({ packageName: compact(item.notification.packageName, 160), status: "retained", guard: "api-failure" });`,
  `      silentLog({ packageName: compact(item.notification.packageName, 160), status: "retained", guard: "api-failure" });
      if (item.notification.somarkHeld === true) await releaseHeld(item.notification.key, "show");`);

// 6. Sync rules and the gate each tick, after the outbox flush and before listing.
replaceOnce("tick sync",
  `  await checkBattery(state);
  await flushOutbox(state);

  let notifications;`,
  `  await checkBattery(state);
  await flushOutbox(state);
  await syncSomark(state, interests);

  let notifications;`);

replaceOnce("somark functions",
  `function saveState(state) {`,
  `// ---------- Somark sync ----------

async function releaseHeld(key, verdict) {
  try {
    const result = await nodeInvoke("somark.notifications.gate.release", { key: String(key), verdict });
    return result?.ok === true;
  } catch (error) {
    opLog("somark_release_failed", { verdict, error: compact(error?.message, 160), fallback: "the phone shows it after its hold timeout" });
    return false;
  }
}

async function syncSomark(state, interests) {
  const now = Date.now();
  if (!somark.available) {
    if (now - somark.checkedAt < somarkRecheckMs) return;
    somark.checkedAt = now;
    try {
      const result = await nodeInvoke("somark.capabilities", {});
      if (result?.ok === false) throw new Error(result?.error?.message || "somark.capabilities failed");
      Object.assign(somark, { available: true, rulesPushedHash: null, rulesPushedAt: 0, gateEnabled: null, lastError: null });
      opLog("somark_detected");
    } catch (error) {
      somark.lastError = compact(error?.message, 160);
      state.somark = { available: false, gateEnabled: false, lastError: somark.lastError };
      return;
    }
  }
  try {
    const rules = JSON.parse(readFileSync(rulesExportPath, "utf8"));
    const payload = { rules, interestRulesActive: interests.length > 0 };
    const digest = hash(JSON.stringify(payload));
    if (digest !== somark.rulesPushedHash || now - somark.rulesPushedAt > somarkRulesResyncMs) {
      const result = await nodeInvoke("somark.notifications.rules.set", payload);
      if (result?.ok === false) throw new Error(result?.error?.message || "rules.set failed");
      somark.rulesPushedHash = digest;
      somark.rulesPushedAt = now;
      opLog("somark_rules_pushed", { learnedSources: rules.learnedPromoSources?.length || 0, interestRulesActive: payload.interestRulesActive });
    }
    // The gate needs the classifier: without it nothing could be released except by the phone's timeout.
    const wantGate = Boolean(apiKey && apiModel);
    if (somark.gateEnabled !== wantGate) {
      const result = await nodeInvoke("somark.notifications.gate.set", { enabled: wantGate, holdTimeoutMs: somarkGateHoldMs });
      if (result?.ok === false) throw new Error(result?.error?.message || "gate.set failed");
      somark.gateEnabled = wantGate;
      opLog("somark_gate_set", { enabled: wantGate });
    }
    somark.lastError = null;
    state.somark = { available: true, gateEnabled: somark.gateEnabled, rulesPushedAt: new Date(somark.rulesPushedAt).toISOString(), lastError: null };
  } catch (error) {
    somark.lastError = compact(error?.message, 160);
    opLog("somark_sync_failed", { error: somark.lastError });
    if (/unknown command|not allowed|not permitted|not supported|does not support|not connected|unknown node|not found/i.test(somark.lastError)) {
      somark.available = false;
      somark.checkedAt = now;
    }
    state.somark = { available: somark.available, gateEnabled: Boolean(somark.gateEnabled), lastError: somark.lastError };
  }
}

function saveState(state) {`);

// 7. Show it in PHONE_STATE.md.
replaceOnce("markdown",
  "    `Phone push: ${pushState}`,",
  "    `Phone push: ${pushState}`,\n    `Somark app: ${state.somark?.available ? `connected, gate ${state.somark.gateEnabled ? \"on\" : \"off\"}` : `not detected${state.somark?.lastError ? ` (${state.somark.lastError})` : \"\"}`}`,");

writeFileSync(output, src);
console.log(JSON.stringify({ patched: output, bytes: src.length }));
