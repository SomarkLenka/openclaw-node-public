#!/usr/bin/env bash
# Ephemeral DigitalOcean runners for the Somark Android APK workflow.
#
#   do.sh launch    create a droplet (latest somark-ci snapshot, else fresh Ubuntu) whose
#                   user data starts one just-in-time runner per role, then wait until every
#                   runner is online. Writes step outputs. Cleans up after itself on failure.
#   do.sh teardown  optionally refresh the snapshot from this run's droplet, destroy the
#                   droplet, deregister its runners, and write the cost and timing report.
#   do.sh sweep     destroy somark-ci droplets older than SWEEP_AFTER_MINUTES (orphans of a
#                   run whose teardown never ran). launch runs it first; the scheduled sweep is
#                   .github/workflows/somark-do-sweeper.yml in SomarkLenka/somark-knowledge.
#
# Safety: this script only ever destroys droplets that carry the somark-ci tag and only
# deletes snapshots whose name starts with somark-ci-, so the token cannot be pointed at the
# agents' VPS or anything else on the account by a bug here.
#
# Environment: DO_TOKEN (DigitalOcean), GH_ADMIN_TOKEN (Administration: read and write on this
# repository, for JIT configs and runner cleanup), GITHUB_TOKEN (job report), plus the GitHub
# Actions defaults (GITHUB_REPOSITORY, GITHUB_RUN_ID, GITHUB_RUN_ATTEMPT, GITHUB_OUTPUT, ...).
set -euo pipefail

DO_API="${SOMARK_DO_API:-https://api.digitalocean.com/v2}"
CI_TAG="somark-ci"
SNAPSHOT_PREFIX="somark-ci-"
BASE_IMAGE="ubuntu-24-04-x64"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

REPO="${GITHUB_REPOSITORY:?}"
RUN_ID="${GITHUB_RUN_ID:?}"
RUN_ATTEMPT="${GITHUB_RUN_ATTEMPT:-1}"
PREFIX="somark-do-${RUN_ID}-${RUN_ATTEMPT}"
RUN_TAG="somark-run-${RUN_ID}-${RUN_ATTEMPT}"
REGION="${SOMARK_DO_REGION:-blr1}"
SIZE="${SOMARK_DO_SIZE:-c-16}"
OUTPUT_FILE="${GITHUB_OUTPUT:-/dev/null}"
SUMMARY_FILE="${GITHUB_STEP_SUMMARY:-/dev/null}"

log() { printf '[somark-do] %s\n' "$*" >&2; }
warn() { printf '::warning::%s\n' "$*" >&2; }
out() { printf '%s=%s\n' "$1" "$2" >> "${OUTPUT_FILE}"; }
now() { date -u +%s; }
iso_to_epoch() { date -u -d "$1" +%s; }

# do_api METHOD PATH [JSON]: prints the response body; returns 1 on a non-2xx status.
# Creates are never retried (a retry could create a second droplet); reads and deletes are.
do_api() {
  local method="$1" path="$2" body="${3-}" tmp status
  tmp="$(mktemp)"
  local args=(-sS --max-time 60 -o "${tmp}" -w '%{http_code}' -X "${method}"
    -H "Authorization: Bearer ${DO_TOKEN:?DO_TOKEN is not set}" -H "Content-Type: application/json")
  if [[ "${method}" == GET || "${method}" == DELETE ]]; then
    args+=(--retry 3 --retry-delay 2)
  fi
  [[ -n "${body}" ]] && args+=(--data-binary "${body}")
  status="$(curl "${args[@]}" "${DO_API}${path}")" || status="000"
  if [[ "${status}" != 2* ]]; then
    log "DigitalOcean ${method} ${path%%\?*}: HTTP ${status} $(head -c 300 "${tmp}" | tr '\n' ' ')"
    rm -f "${tmp}"
    return 1
  fi
  cat "${tmp}"
  rm -f "${tmp}"
}

gh_admin() { GH_TOKEN="${GH_ADMIN_TOKEN:?GH_ADMIN_TOKEN is not set}" gh api "$@"; }

# Polls a DigitalOcean action until it completes; returns 1 on error or timeout.
wait_action() {
  local id="$1" timeout="$2" start status
  start="$(now)"
  while (( $(now) - start < timeout )); do
    status="$(do_api GET "/actions/${id}" | jq -r '.action.status')" || status="unknown"
    case "${status}" in
      completed) return 0 ;;
      errored) log "action ${id} errored"; return 1 ;;
    esac
    sleep 5
  done
  log "action ${id} did not complete within ${timeout}s"
  return 1
}

droplet_action() {
  local droplet="$1" body="$2"
  do_api POST "/droplets/${droplet}/actions" "${body}" | jq -r '.action.id'
}

# Destroys one droplet, but only after confirming it carries the somark-ci tag.
destroy_droplet() {
  local droplet="$1" info
  if ! info="$(do_api GET "/droplets/${droplet}")"; then
    log "droplet ${droplet} not found (already destroyed?)"
    return 0
  fi
  if ! jq -e --arg t "${CI_TAG}" '.droplet.tags | index($t)' <<<"${info}" >/dev/null; then
    printf '::error::Refusing to destroy droplet %s: it has no %s tag.\n' "${droplet}" "${CI_TAG}" >&2
    return 1
  fi
  do_api DELETE "/droplets/${droplet}" >/dev/null && log "destroyed droplet ${droplet}"
}

# Removes this run's runner registrations (JIT runners that never took a job stay listed).
delete_runners() {
  local prefix="$1" ids id
  ids="$(gh_admin "repos/${REPO}/actions/runners?per_page=100" --paginate \
    --jq ".runners[] | select(.name | startswith(\"${prefix}\")) | .id" 2>/dev/null)" || return 0
  for id in ${ids}; do
    gh_admin -X DELETE "repos/${REPO}/actions/runners/${id}" >/dev/null 2>&1 && log "removed runner ${id}" || true
  done
}

latest_snapshot() {
  do_api GET "/snapshots?resource_type=droplet&per_page=200" |
    jq -c --arg p "${SNAPSHOT_PREFIX}" --arg r "${REGION}" \
      '[.snapshots[] | select(.name | startswith($p)) | select(.regions | index($r))] | sort_by(.created_at) | last // empty'
}

cmd_sweep() {
  local max_age="${SWEEP_AFTER_MINUTES:-150}" droplets cutoff id name created
  cutoff=$(( $(now) - max_age * 60 ))
  droplets="$(do_api GET "/droplets?tag_name=${CI_TAG}&per_page=200")" || return 1
  while IFS=$'\t' read -r id name created; do
    [[ -n "${id}" ]] || continue
    if (( $(iso_to_epoch "${created}") < cutoff )); then
      warn "Destroying orphaned CI droplet ${name} (${id}), created ${created}."
      destroy_droplet "${id}" || true
    fi
  done < <(jq -r '.droplets[] | [.id, .name, .created_at] | @tsv' <<<"${droplets}")
}

cmd_launch() {
  local roles="${SOMARK_ROLES:?SOMARK_ROLES is not set}" snapshot image image_kind snapshot_name="" snapshot_created=""
  local keys user_data role jit body response droplet created launched_at timeout online wanted start

  cmd_sweep || warn "Orphan sweep failed; continuing."

  snapshot="$(latest_snapshot)" || return 1
  if [[ -n "${snapshot}" ]]; then
    image="$(jq -r .id <<<"${snapshot}")"
    snapshot_name="$(jq -r .name <<<"${snapshot}")"
    snapshot_created="$(jq -r .created_at <<<"${snapshot}")"
    image_kind="snapshot"
    timeout="${SOMARK_DO_BOOT_TIMEOUT:-300}"
  else
    image="${BASE_IMAGE}"
    image_kind="base"
    # A fresh image installs packages, the runner and Node before the runners can start.
    timeout="${SOMARK_DO_BASE_BOOT_TIMEOUT:-900}"
    warn "No ${SNAPSHOT_PREFIX}* snapshot in ${REGION} yet: building from a fresh ${BASE_IMAGE} (slow, once)."
  fi
  log "image: ${image_kind} ${snapshot_name:-${image}}"

  # Without an SSH key DigitalOcean emails a root password for every droplet.
  keys="$(do_api GET "/account/keys?per_page=200" | jq -c '[.ssh_keys[].id]')" || keys='[]'
  [[ "${keys}" != "[]" ]] || warn "No SSH key on the DigitalOcean account: each droplet will email a root password. Add one under Settings > Security."

  user_data="#!/bin/bash"$'\n'"SOMARK_ROLES=$(printf '%q' "${roles}")"$'\n'
  for role in ${roles}; do
    body="$(jq -nc --arg n "${PREFIX}-${role}" '{name: $n, runner_group_id: 1, labels: [$n], work_folder: "_work"}')"
    if ! response="$(gh_admin -X POST "repos/${REPO}/actions/runners/generate-jitconfig" --input - <<<"${body}")"; then
      log "could not create a JIT runner config (SOMARK_RUNNER_ADMIN_TOKEN needs Administration: read and write)"
      delete_runners "${PREFIX}-"
      return 1
    fi
    jit="$(jq -r .encoded_jit_config <<<"${response}")"
    echo "::add-mask::${jit}"
    user_data+="SOMARK_JIT_${role^^}=$(printf '%q' "${jit}")"$'\n'
  done
  user_data+="$(cat "${SCRIPT_DIR}/boot.sh")"

  body="$(jq -nc \
    --arg name "${PREFIX}" --arg region "${REGION}" --arg size "${SIZE}" --arg image "${image}" \
    --argjson keys "${keys}" --arg ci "${CI_TAG}" --arg run "${RUN_TAG}" --arg ud "${user_data}" \
    '{name: $name, region: $region, size: $size, image: (try ($image | tonumber) catch $image),
      ssh_keys: $keys, tags: [$ci, $run], user_data: $ud, ipv6: false, monitoring: false,
      with_droplet_agent: false}')"
  launched_at="$(now)"
  if ! response="$(do_api POST "/droplets" "${body}")"; then
    log "droplet create failed (size ${SIZE} in ${REGION}: check availability and the account's droplet limit)"
    delete_runners "${PREFIX}-"
    # A create that timed out client-side may still have succeeded.
    do_api DELETE "/droplets?tag_name=${RUN_TAG}" >/dev/null 2>&1 || true
    return 1
  fi
  droplet="$(jq -r .droplet.id <<<"${response}")"
  created="$(jq -r .droplet.created_at <<<"${response}")"
  log "created droplet ${droplet} (${SIZE}, ${REGION})"
  out droplet-id "${droplet}"
  out image-kind "${image_kind}"
  out snapshot-name "${snapshot_name}"
  out snapshot-created "${snapshot_created}"
  out droplet-created "${created}"

  wanted="$(wc -w <<<"${roles}" | tr -d ' ')"
  start="$(now)"
  online=0
  while (( $(now) - start < timeout )); do
    online="$(gh_admin "repos/${REPO}/actions/runners?per_page=100" --paginate \
      --jq "[.runners[] | select(.name | startswith(\"${PREFIX}-\")) | select(.status == \"online\")] | length" 2>/dev/null |
      awk '{ total += $1 } END { print total + 0 }')" || online=0
    if (( online >= wanted )); then
      out boot-seconds "$(( $(now) - launched_at ))"
      log "all ${wanted} runner(s) online after $(( $(now) - launched_at ))s"
      return 0
    fi
    sleep 3
  done
  log "only ${online}/${wanted} runner(s) online after ${timeout}s; destroying the droplet"
  destroy_droplet "${droplet}" || true
  delete_runners "${PREFIX}-"
  out droplet-id ""
  return 1
}

# Decides whether this run's droplet should become the next snapshot. Only pushes and manual
# runs whose tests and build passed may do it, so a pull request never writes the image that
# later signs release builds.
should_refresh() {
  local hash="${DEPS_HASH:-}" name="${SNAPSHOT_NAME:-}" created="${SNAPSHOT_CREATED:-}"
  local max_days="${SOMARK_DO_SNAPSHOT_MAX_AGE_DAYS:-7}"
  [[ "${EVENT_NAME:-}" == push || "${EVENT_NAME:-}" == workflow_dispatch ]] || { REFRESH_REASON="not a push or manual run"; return 1; }
  [[ "${TEST_RESULT:-}" == success && "${BUILD_RESULT:-}" == success ]] || { REFRESH_REASON="tests or build did not pass"; return 1; }
  [[ "${FORCE_REFRESH:-false}" == true ]] && { REFRESH_REASON="requested"; return 0; }
  [[ -n "${name}" ]] || { REFRESH_REASON="no snapshot yet"; return 0; }
  [[ -n "${hash}" && "${name}" != *"-${hash:0:12}" ]] && { REFRESH_REASON="Gradle dependency files changed"; return 0; }
  if [[ -n "${created}" ]] && (( $(now) - $(iso_to_epoch "${created}") > max_days * 86400 )); then
    REFRESH_REASON="snapshot older than ${max_days} days"
    return 0
  fi
  REFRESH_REASON="snapshot is current"
  return 1
}

refresh_snapshot() {
  local droplet="$1" action name keep snapshots id old_ids
  name="${SNAPSHOT_PREFIX}$(date -u +%Y%m%d-%H%M)-${DEPS_HASH:0:12}"
  name="${name%-}"
  log "refreshing snapshot as ${name}"
  # A clean shutdown first, so the file system in the image is consistent.
  if action="$(droplet_action "${droplet}" '{"type":"shutdown"}')" && wait_action "${action}" 120; then
    :
  else
    action="$(droplet_action "${droplet}" '{"type":"power_off"}')" && wait_action "${action}" 120 || return 1
  fi
  action="$(droplet_action "${droplet}" "$(jq -nc --arg n "${name}" '{type: "snapshot", name: $n}')")" || return 1
  wait_action "${action}" "${SOMARK_DO_SNAPSHOT_TIMEOUT:-1800}" || return 1
  NEW_SNAPSHOT="${name}"

  keep="${SOMARK_DO_SNAPSHOT_KEEP:-2}"
  (( keep >= 1 )) || keep=1
  snapshots="$(do_api GET "/snapshots?resource_type=droplet&per_page=200")" || return 0
  old_ids="$(jq -r --arg p "${SNAPSHOT_PREFIX}" --arg r "${REGION}" --argjson k "${keep}" \
    '[.snapshots[] | select(.name | startswith($p)) | select(.regions | index($r))] | sort_by(.created_at) | reverse | .[$k:] | .[].id' <<<"${snapshots}")"
  for id in ${old_ids}; do
    do_api DELETE "/snapshots/${id}" >/dev/null && log "deleted old snapshot ${id}" || true
  done
  NEW_SNAPSHOT_GB="$(jq -r --arg n "${name}" '.snapshots[] | select(.name == $n) | .size_gigabytes' <<<"${snapshots}" | head -1)"
}

fmt_secs() { local s="$1"; printf '%dm %02ds' $(( s / 60 )) $(( s % 60 )); }

cmd_teardown() {
  local droplet="${DROPLET_ID:?}" info created price size_slug lifetime billed cost destroyed_at
  local refreshed="no" jobs run_created apk_done report
  REFRESH_REASON=""
  NEW_SNAPSHOT=""
  NEW_SNAPSHOT_GB=""

  if ! info="$(do_api GET "/droplets/${droplet}")"; then
    warn "Droplet ${droplet} is already gone."
    info='{}'
  fi
  created="$(jq -r '.droplet.created_at // empty' <<<"${info}")"
  price="$(jq -r '.droplet.size.price_hourly // empty' <<<"${info}")"
  size_slug="$(jq -r '.droplet.size_slug // empty' <<<"${info}")"

  if [[ -n "${created}" ]] && should_refresh; then
    if refresh_snapshot "${droplet}"; then
      refreshed="yes (${REFRESH_REASON})"
    else
      warn "Snapshot refresh failed; the previous snapshot stays in use."
      refreshed="failed (${REFRESH_REASON})"
    fi
  else
    refreshed="no (${REFRESH_REASON:-droplet gone})"
  fi

  destroy_droplet "${droplet}" || true
  do_api DELETE "/droplets?tag_name=${RUN_TAG}" >/dev/null 2>&1 || true
  destroyed_at="$(now)"
  delete_runners "${PREFIX}-"

  # Bundled droplets bill per second with a 60-second minimum (DigitalOcean pricing docs, 2026).
  lifetime=0; billed=0; cost="unknown"
  if [[ -n "${created}" ]]; then
    lifetime=$(( destroyed_at - $(iso_to_epoch "${created}") ))
    billed=$(( lifetime < 60 ? 60 : lifetime ))
    [[ -n "${price}" ]] && cost="$(awk -v s="${billed}" -v p="${price}" 'BEGIN { printf "$%.4f", s * p / 3600 }')"
  fi

  jobs="$(GH_TOKEN="${GITHUB_TOKEN:?}" gh api "repos/${REPO}/actions/runs/${RUN_ID}/attempts/${RUN_ATTEMPT}/jobs?per_page=50")" || jobs='{"jobs":[]}'
  run_created="$(GH_TOKEN="${GITHUB_TOKEN}" gh api "repos/${REPO}/actions/runs/${RUN_ID}" --jq .run_started_at 2>/dev/null)" || run_created=""
  apk_done="$(jq -r '[.jobs[] | select(.name | test("^(Publish|Build Somark)")) | .completed_at // empty] | max // empty' <<<"${jobs}")"

  {
    echo "### Somark DigitalOcean runner"
    echo ""
    echo "| | |"
    echo "|---|---|"
    echo "| Droplet | \`${size_slug:-${SIZE}}\` in \`${REGION}\` from ${IMAGE_KIND:-?} \`${SNAPSHOT_NAME:-${BASE_IMAGE}}\` |"
    echo "| Launch to runners online | $(fmt_secs "${BOOT_SECONDS:-0}") |"
    if [[ -n "${run_created}" && -n "${apk_done}" ]]; then
      echo "| Run start to APK built/published | $(fmt_secs $(( $(iso_to_epoch "${apk_done}") - $(iso_to_epoch "${run_created}") ))) |"
    fi
    echo "| Droplet lifetime (billed) | $(fmt_secs "${lifetime}") ($(fmt_secs "${billed}")) |"
    echo "| Droplet cost | ${cost} at \$${price:-?}/hour, per-second billing |"
    echo "| Snapshot refreshed | ${refreshed}${NEW_SNAPSHOT:+, \`${NEW_SNAPSHOT}\`}${NEW_SNAPSHOT_GB:+ (${NEW_SNAPSHOT_GB} GB, about \$$(awk -v g="${NEW_SNAPSHOT_GB}" 'BEGIN { printf "%.2f", g * 0.06 }')/month each)} |"
    echo ""
    echo "| Job | Waited for runner | Ran |"
    echo "|---|---|---|"
    jq -r '.jobs[] | select(.started_at and .completed_at) |
      [.name, ((.started_at | fromdateiso8601) - (.created_at | fromdateiso8601)), ((.completed_at | fromdateiso8601) - (.started_at | fromdateiso8601))] | @tsv' <<<"${jobs}" |
      while IFS=$'\t' read -r name waited ran; do
        echo "| ${name} | $(fmt_secs "${waited}") | $(fmt_secs "${ran}") |"
      done
  } | tee -a "${SUMMARY_FILE}"

  report="$(jq -nc --arg run "${RUN_ID}" --arg attempt "${RUN_ATTEMPT}" --arg size "${size_slug:-${SIZE}}" --arg region "${REGION}" \
    --arg image "${SNAPSHOT_NAME:-${BASE_IMAGE}}" --arg boot "${BOOT_SECONDS:-}" --arg lifetime "${lifetime}" --arg billed "${billed}" \
    --arg cost "${cost}" --arg refreshed "${refreshed}" --arg snapshot "${NEW_SNAPSHOT}" --argjson jobs "$(jq -c '[.jobs[] | {name, created_at, started_at, completed_at, conclusion}]' <<<"${jobs}")" \
    '{run_id: $run, attempt: $attempt, size: $size, region: $region, image: $image, boot_seconds: $boot,
      lifetime_seconds: $lifetime, billed_seconds: $billed, cost_usd: $cost, snapshot_refreshed: $refreshed,
      new_snapshot: $snapshot, jobs: $jobs}')"
  printf '%s\n' "${report}" > "${RUNNER_TEMP:-/tmp}/somark-do-report.json"
  out report-file "${RUNNER_TEMP:-/tmp}/somark-do-report.json"
}

case "${1:-}" in
  launch) cmd_launch ;;
  teardown) cmd_teardown ;;
  sweep) cmd_sweep ;;
  *) echo "usage: do.sh launch|teardown|sweep" >&2; exit 2 ;;
esac
