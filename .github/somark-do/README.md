# Somark builds on throwaway DigitalOcean droplets

With `SOMARK_RUNNER=do` (repository variable) or the manual-run input `runner: do`, the Somark
Android APK workflow (`.github/workflows/somark-android-apk.yml`) runs its test, build and publish
jobs on a DigitalOcean droplet that exists only for that run:

1. **pick-runner** (GitHub-hosted, a few seconds of work) sweeps orphaned CI droplets, finds the
   newest `somark-ci-*` snapshot in the region, asks GitHub for one just-in-time (JIT) runner
   config per job, and creates the droplet with those configs in its user data. It waits until
   every runner is online (normally under a minute) and hands each job its own runner label.
   If anything fails (no token, size unavailable, droplet limit, runners not online within 5
   minutes) it destroys what it made and the run continues on `ubuntu-latest`.
2. **test**, **build** and **publish** run on the droplet. Test and build run side by side; each
   JIT runner takes exactly one job and exits. Gradle, the Android SDK, JDKs, Node, the pnpm
   store and each job's previous checkout are already on disk from the snapshot, so the toolchain
   caches are not downloaded and Gradle runs with `--build-cache` and a larger heap.
3. **teardown** (GitHub-hosted, `if: always()`, so it also runs when a job fails or the run is
   cancelled) refreshes the snapshot when it is due, destroys the droplet, deregisters its
   runners, and writes the cost and timing report to the run summary and to the somark.org event
   log (type `ci.somark.build`).
4. A scheduled sweep in `SomarkLenka/somark-knowledge` (`.github/workflows/somark-do-sweeper.yml`,
   every 3 hours) destroys any `somark-ci` droplet older than 150 minutes, in case a teardown
   never ran. Each launch sweeps first as well.

`do.sh` only ever destroys droplets tagged `somark-ci` and only deletes snapshots named
`somark-ci-*`; it refuses anything else.

## Snapshots

There is no separate image pipeline: a successful **push or manual** run snapshots its own
droplet after the APK is published (so the refresh never delays the build), when

- no snapshot exists yet in the region (the very first run boots plain Ubuntu 24.04 and
  provisions it, which takes about 10 to 15 minutes once),
- the Gradle dependency files changed (`libs.versions.toml`, `*.gradle.kts`, `gradle.properties`,
  the wrapper); the snapshot name ends with their hash,
- the snapshot is older than `SOMARK_DO_SNAPSHOT_MAX_AGE_DAYS` (default 7), which also keeps the
  baked-in actions runner current, or
- the manual run sets `refresh-snapshot`.

Pull request runs never write a snapshot, so the image that signs release builds only ever comes
from code on a pushed branch. The newest `SOMARK_DO_SNAPSHOT_KEEP` snapshots (default 2) are kept;
older ones are deleted. A refresh keeps the droplet alive for a few more minutes (shutdown plus
snapshot), visible in that run's report.

## One-time setup

**1. DigitalOcean API token.** cloud.digitalocean.com > API > Tokens > Generate New Token. Name
`somark-ci`, expiry as you prefer (a year is reasonable; the token cannot be edited later, only
replaced), **Custom Scopes**, and tick only:

| Resource            | Scopes                       | Why                                                                                                                             |
| ------------------- | ---------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| droplet             | create, read, update, delete | create the build machine, shut it down for a snapshot, destroy it                                                               |
| snapshot            | read, delete                 | find the newest snapshot, rotate old ones                                                                                       |
| image               | read, create                 | boot from a snapshot or Ubuntu; `create` is a hedge, since DigitalOcean does not document which scope the snapshot action needs |
| tag                 | create                       | tag droplets `somark-ci` and `somark-run-*` at creation                                                                         |
| ssh_key             | read                         | attach your account's SSH keys, so DigitalOcean does not email a root password for every droplet                                |
| actions             | read                         | wait for shutdown and snapshot to finish                                                                                        |
| regions, sizes, vpc | read                         | required by DigitalOcean for `droplet:create`                                                                                   |

The panel may add read scopes on its own; that is expected. Then:

```
gh secret set SOMARK_DO_TOKEN -R SomarkLenka/openclaw-node
gh secret set SOMARK_DO_TOKEN -R SomarkLenka/somark-knowledge
```

(each prompts for the value). Make sure the account has at least one SSH key under
Settings > Security (your PC's public key is fine; nothing ever logs in with it).

DigitalOcean tokens are team-wide: one with `droplet:delete` could delete the agents' VPS if it
is in the same team. The script cannot, but a leaked token could. For full isolation, create the
token in a separate DigitalOcean team used only for CI.

**2. GitHub token for JIT runners.** github.com > Settings > Developer settings > Fine-grained
tokens > Generate: repository `SomarkLenka/openclaw-node` only, Repository permissions >
Administration: **Read and write** (nothing else). Then:

```
gh secret set SOMARK_RUNNER_ADMIN_TOKEN -R SomarkLenka/openclaw-node
```

It also serves the laptop status check, so `SOMARK_RUNNER_STATUS_TOKEN` can be deleted.

**3. Try it.** Actions > Somark Android APK > Run workflow, branch `somark/phase-2`, runner `do`.
The first run provisions from plain Ubuntu and writes the first snapshot; the second is the real
measurement. Compare "Run start to APK built/published" in the run summary with a GitHub-hosted
run. To make it the default for every push and PR: `gh variable set SOMARK_RUNNER -R
SomarkLenka/openclaw-node --body do`. `--body github` or deleting the variable goes back.

## Settings (repository variables, all optional)

| Variable                          | Default |                                                                                                                                                                                              |
| --------------------------------- | ------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `SOMARK_DO_SIZE`                  | `c-16`  | 16 dedicated vCPU, 32 GB, $0.50/hour. Snapshots from a 200 GB disk only restore to sizes with at least 200 GB, so moving down to `c-8` needs a fresh bootstrap (delete the snapshots first). |
| `SOMARK_DO_REGION`                | `blr1`  | A region without a snapshot bootstraps from Ubuntu on its first run.                                                                                                                         |
| `SOMARK_DO_SNAPSHOT_KEEP`         | `2`     | Snapshots kept after a refresh.                                                                                                                                                              |
| `SOMARK_DO_SNAPSHOT_MAX_AGE_DAYS` | `7`     | Age that triggers a refresh.                                                                                                                                                                 |

## Cost

Bundled droplets bill per second with a 60-second minimum (since 1 January 2026), and a droplet
bills while powered off until it is destroyed. A typical warm run keeps the droplet for about 4 to
6 minutes, roughly $0.03 to $0.05 on `c-16`; a run that refreshes the snapshot adds a few minutes.
Snapshots cost $0.06 per GB per month (about $1.50 each for a ~25 GB image, so about $3 a month
for two). Each run's summary shows the measured figures.

## Files

- `do.sh`: launch, teardown (snapshot refresh, destroy, report) and sweep.
- `boot.sh`: the droplet's cloud-init script. Provisions a fresh image (packages, `runner` user
  with passwordless sudo as on GitHub-hosted images, actions/runner checksum-verified, Node in
  `/opt/hostedtoolcache`), then starts one JIT runner per job under systemd. Boot log:
  `/var/log/somark-boot.log` on the droplet.
