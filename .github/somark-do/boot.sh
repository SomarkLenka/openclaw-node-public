# shellcheck shell=bash
# Somark CI droplet boot script (runs once per droplet, as root, through cloud-init user data).
#
# `do.sh launch` prepends a `#!/bin/bash` line, SOMARK_ROLES (for example "test build publish")
# and one SOMARK_JIT_<ROLE> just-in-time runner config per role, then hands the result to
# DigitalOcean as user data. On a fresh Ubuntu image it provisions everything first (packages,
# runner user, actions/runner, Node); a droplet made from a somark-ci snapshot skips straight to
# starting the runners. Each JIT config is single use: the runner takes exactly one job and exits.
set -euo pipefail
umask 022
exec >>/var/log/somark-boot.log 2>&1

log() { printf '[%s +%ss] %s\n' "$(date -u +%H:%M:%S)" "$(cut -d' ' -f1 /proc/uptime)" "$*"; }
log "somark boot: roles '${SOMARK_ROLES:-}'"

RUNNER_HOME=/home/runner
TEMPLATE=/opt/actions-runner
TOOLCACHE=/opt/hostedtoolcache
MARKER=/opt/somark/provisioned
# Keep in step with the node-version default in .github/actions/setup-node-env/action.yml.
# A mismatch only costs a per-job download; ensure-node.sh still finds or fetches the right one.
NODE_VERSION="${SOMARK_NODE_VERSION:-24.22.1}"

apt_install() {
  DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=300 install -y -qq --no-install-recommends "$@"
}

install_runner() {
  local release version sha archive tmp
  if ! release="$(curl -fsSL --max-time 20 https://api.github.com/repos/actions/runner/releases/latest)"; then
    log "could not read the latest actions/runner release; keeping the installed runner"
    [[ -x "${TEMPLATE}/run.sh" ]] && return 0
    return 1
  fi
  version="$(jq -r '.tag_name | ltrimstr("v")' <<<"${release}")"
  if [[ -x "${TEMPLATE}/run.sh" && "$(cat "${TEMPLATE}/.somark-runner-version" 2>/dev/null)" == "${version}" ]]; then
    return 0
  fi
  # The release notes carry each archive's SHA-256 between BEGIN/END SHA markers.
  sha="$(jq -r .body <<<"${release}" | sed -nE 's/.*<!-- BEGIN SHA linux-x64 -->([0-9a-f]{64})<!-- END SHA linux-x64 -->.*/\1/p' | head -1)"
  [[ -n "${version}" && -n "${sha}" ]] || { log "runner release has no linux-x64 checksum"; return 1; }
  archive="actions-runner-linux-x64-${version}.tar.gz"
  tmp="$(mktemp -d)"
  log "installing actions/runner ${version}"
  curl -fsSL --max-time 300 -o "${tmp}/${archive}" "https://github.com/actions/runner/releases/download/v${version}/${archive}"
  printf '%s  %s\n' "${sha}" "${tmp}/${archive}" | sha256sum --check --strict --quiet
  mkdir -p "${tmp}/runner"
  tar xzf "${tmp}/${archive}" -C "${tmp}/runner"
  "${tmp}/runner/bin/installdependencies.sh" >/dev/null
  printf '%s\n' "${version}" > "${tmp}/runner/.somark-runner-version"
  rm -rf "${TEMPLATE}"
  mv "${tmp}/runner" "${TEMPLATE}"
  rm -rf "${tmp}"
}

install_node() {
  local dest="${TOOLCACHE}/node/${NODE_VERSION}/x64" tmp file
  [[ -x "${dest}/bin/node" ]] && return 0
  tmp="$(mktemp -d)"
  file="node-v${NODE_VERSION}-linux-x64.tar.xz"
  log "installing Node ${NODE_VERSION} into the tool cache"
  curl -fsSL --max-time 120 -o "${tmp}/${file}" "https://nodejs.org/dist/v${NODE_VERSION}/${file}"
  curl -fsSL --max-time 30 -o "${tmp}/SHASUMS256.txt" "https://nodejs.org/dist/v${NODE_VERSION}/SHASUMS256.txt"
  (cd "${tmp}" && grep " ${file}\$" SHASUMS256.txt | sha256sum --check --strict --quiet)
  mkdir -p "${dest}"
  tar -xJf "${tmp}/${file}" -C "${dest}" --strip-components=1
  touch "${dest}.complete"
  chown -R runner:runner "${TOOLCACHE}"
  rm -rf "${tmp}"
}

provision() {
  log "provisioning a fresh image"
  # Background apt jobs hold the dpkg lock and compete for CPU on every boot of a build machine.
  systemctl disable --now unattended-upgrades.service apt-daily.timer apt-daily-upgrade.timer 2>/dev/null || true
  systemctl mask apt-daily.service apt-daily-upgrade.service 2>/dev/null || true
  systemctl disable --now snapd.service snapd.socket snapd.seeded.service 2>/dev/null || true
  apt-get -o DPkg::Lock::Timeout=300 update -qq
  apt_install ca-certificates curl git jq unzip zip tar gzip xz-utils build-essential python3 libicu74

  id runner >/dev/null 2>&1 || useradd -m -s /bin/bash runner
  # Composite actions call `sudo -n` for a few setup steps, as on GitHub-hosted images.
  printf 'runner ALL=(ALL) NOPASSWD:ALL\n' > /etc/sudoers.d/90-somark-runner
  chmod 440 /etc/sudoers.d/90-somark-runner
  install -d -o runner -g runner "${TOOLCACHE}" "${RUNNER_HOME}/work" "${RUNNER_HOME}/runners"

  install_runner
  install_node
  mkdir -p "$(dirname "${MARKER}")"
  date -u +%Y-%m-%dT%H:%M:%SZ > "${MARKER}"
  log "provisioning done"
}

start_runner() {
  local role="$1" var jit dir work
  var="SOMARK_JIT_${role^^}"
  jit="${!var:-}"
  [[ -n "${jit}" ]] || { log "no JIT config for role ${role}"; return 0; }
  dir="${RUNNER_HOME}/runners/${role}"
  work="${RUNNER_HOME}/work/${role}"
  rm -rf "${dir}"
  cp -a "${TEMPLATE}" "${dir}"
  install -d -o runner -g runner "${work}"
  # The work folder (checkout, _actions downloads) survives in the snapshot; the runner itself is fresh.
  ln -sfn "${work}" "${dir}/_work"
  cat > "${dir}/.env" <<EOF
LANG=C.UTF-8
RUNNER_TOOL_CACHE=${TOOLCACHE}
AGENT_TOOLSDIRECTORY=${TOOLCACHE}
ImageOS=ubuntu24
EOF
  printf 'SOMARK_JIT=%q\n' "${jit}" > "${dir}/.somark-jit"
  chmod 600 "${dir}/.somark-jit"
  cat > "${dir}/somark-start.sh" <<'EOF'
#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ./.somark-jit
rm -f ./.somark-jit
exec ./run.sh --jitconfig "${SOMARK_JIT}"
EOF
  chmod 755 "${dir}/somark-start.sh"
  chown -R runner:runner "${dir}"
  # actions/checkout removes its auth header in a post step; scrub any a cancelled job left behind.
  local gitconfig
  while IFS= read -r -d '' gitconfig; do
    git config --file "${gitconfig}" --unset-all http.https://github.com/.extraheader || true
  done < <(find "${work}" -maxdepth 4 -path '*/.git/config' -type f -print0 2>/dev/null)
  systemd-run --quiet --unit "somark-runner-${role}" --uid runner --gid runner \
    --working-directory "${dir}" --setenv HOME="${RUNNER_HOME}" "${dir}/somark-start.sh"
  log "started runner for ${role}"
}

if [[ ! -f "${MARKER}" ]]; then
  provision
else
  # A snapshot older than the newest runner release still works (runners self-update), but
  # refreshing the template here avoids that per-job update.
  install_runner || true
fi

for role in ${SOMARK_ROLES:-}; do
  start_runner "${role}"
done
log "somark boot: runners started"
