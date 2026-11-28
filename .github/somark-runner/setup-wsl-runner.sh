#!/usr/bin/env bash
# Installs a GitHub Actions self-hosted runner for SomarkLenka/openclaw-node inside WSL2 Ubuntu,
# labelled somark-laptop, as a systemd service. Safe to re-run: it reuses the download and
# replaces an existing registration of the same name.
#
# The registration token is read from RUNNER_TOKEN (or prompted for, hidden). It is never
# printed or written to disk by this script; config.sh exchanges it for the runner's own
# credentials. See README.md next to this file for the one-line command that supplies it.
set -euo pipefail

REPO_URL="https://github.com/SomarkLenka/openclaw-node"
RUNNER_NAME="${RUNNER_NAME:-somark-laptop}"
RUNNER_LABELS="${RUNNER_LABELS:-somark-laptop}"
RUNNER_DIR="${RUNNER_DIR:-$HOME/actions-runner-somark}"

log() { printf '[somark-runner] %s\n' "$*"; }
fail() { printf '[somark-runner] ERROR: %s\n' "$*" >&2; exit 1; }

[[ "$(uname -m)" == "x86_64" ]] || fail "expected x86_64 WSL, got $(uname -m)"
[[ -d /run/systemd/system ]] || fail "systemd is not running in this distro; add [boot] systemd=true to /etc/wsl.conf, run 'wsl --shutdown', then re-run"

log "Installing packages the Somark build needs (sudo may ask for your Linux password)"
sudo apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
  ca-certificates curl git jq unzip zip tar gzip build-essential python3 libicu74 >/dev/null

log "Looking up the latest actions/runner release"
release_json="$(curl -fsSL --max-time 30 https://api.github.com/repos/actions/runner/releases/latest)"
version="$(jq -r '.tag_name | ltrimstr("v")' <<<"$release_json")"
# The release notes carry each archive's SHA-256 between BEGIN/END SHA markers.
expected_sha="$(jq -r .body <<<"$release_json" | sed -nE 's/.*<!-- BEGIN SHA linux-x64 -->([0-9a-f]{64})<!-- END SHA linux-x64 -->.*/\1/p' | head -1)"
[[ -n "$version" && -n "$expected_sha" ]] || fail "could not read the runner version or checksum from the release"
archive="actions-runner-linux-x64-${version}.tar.gz"

mkdir -p "$RUNNER_DIR"
cd "$RUNNER_DIR"
if [[ ! -x ./config.sh || "$(cat .somark-runner-version 2>/dev/null)" != "$version" ]]; then
  if [[ -f .runner ]]; then
    log "Stopping the existing service before upgrading to runner ${version}"
    sudo ./svc.sh stop >/dev/null 2>&1 || true
  fi
  log "Downloading runner ${version}"
  curl -fsSL --max-time 300 -o "$archive" "https://github.com/actions/runner/releases/download/v${version}/${archive}"
  printf '%s  %s\n' "$expected_sha" "$archive" | sha256sum --check --strict --quiet || fail "checksum mismatch for $archive"
  tar xzf "$archive"
  rm -f -- "$archive"
  printf '%s\n' "$version" > .somark-runner-version
fi

token="${RUNNER_TOKEN:-}"
if [[ -z "$token" ]]; then
  read -rsp "Paste the runner registration token (input hidden): " token
  echo
fi
[[ -n "$token" ]] || fail "no registration token given"

if [[ -f .svc_installed ]] || systemctl list-unit-files 2>/dev/null | grep -q "actions.runner.SomarkLenka-openclaw-node.${RUNNER_NAME}"; then
  log "Removing the old service so the runner can re-register"
  sudo ./svc.sh stop >/dev/null 2>&1 || true
  sudo ./svc.sh uninstall >/dev/null 2>&1 || true
fi

log "Registering ${RUNNER_NAME} with ${REPO_URL}"
./config.sh --unattended --replace \
  --url "$REPO_URL" --token "$token" \
  --name "$RUNNER_NAME" --labels "$RUNNER_LABELS" --work _work
unset token RUNNER_TOKEN

log "Installing and starting the systemd service"
sudo ./svc.sh install "$USER"
sudo ./svc.sh start
touch .svc_installed
sudo ./svc.sh status | head -5 || true

log "Done. The runner shows as Idle under Settings > Actions > Runners: ${REPO_URL}/settings/actions/runners"
