# Somark laptop runner

The Somark Android APK workflow (`.github/workflows/somark-android-apk.yml`) runs its jobs on a
self-hosted runner labelled `somark-laptop` (Jagan's laptop, WSL2 Ubuntu 24.04) when that runner
is online, and on `ubuntu-latest` when it is not. The `pick-runner` job makes the choice each run
and writes it to the run summary ("Somark runner: ...").

Why: GitHub-hosted runners for a private repo are 2 vCPU machines that start cold every time
(Gradle, Android SDK and JDK restored from cache). The laptop has 8 cores and keeps
`~/.gradle`, the SDK and the JDK between runs. Why WSL2 and not native Windows: the workflow and
its composite actions are bash-on-Linux (sha256sum, dpkg-deb, `$HOME/.android-sdk`), so a Linux
runner needs no workflow forks.

## One-time setup (Windows Command Prompt)

1. Give WSL all 8 cores. In `%UserProfile%\.wslconfig` set `processors=8` under `[wsl2]`
   (keep `memory=12GB`), then run `wsl --shutdown`.
2. Register the runner. This fetches a one-hour registration token with your `gh` login and hands
   it straight to the script, so it is never shown or saved. `sudo` will ask for your Ubuntu
   password once.

   ```
   for /f "delims=" %t in ('gh api -X POST repos/SomarkLenka/openclaw-node/actions/runners/registration-token --jq .token') do @wsl -d Ubuntu -- env RUNNER_TOKEN=%t bash /mnt/c/Users/scrap/dev/somark-runner/setup-wsl-runner.sh
   ```

   Without `gh`: copy the token from the repo's Settings > Actions > Runners > New self-hosted
   runner page, run `wsl -d Ubuntu -- bash /mnt/c/Users/scrap/dev/somark-runner/setup-wsl-runner.sh`
   and paste it at the hidden prompt.

3. Keep WSL running after you log in (WSL stops an idle distro, which would take the runner
   offline):

   ```
   schtasks /Create /TN "Somark runner keep-alive" /SC ONLOGON /RL LIMITED /F /TR "conhost.exe --headless wsl.exe -d Ubuntu --exec sleep infinity"
   schtasks /Run /TN "Somark runner keep-alive"
   ```

4. Let the workflow see whether the laptop is online. Create a fine-grained personal access token
   (github.com > Settings > Developer settings > Fine-grained tokens) for the `openclaw-node`
   repository only, with Repository permissions > Administration: Read-only. Then:

   ```
   gh secret set SOMARK_RUNNER_STATUS_TOKEN -R SomarkLenka/openclaw-node
   ```

   Until this secret exists every run stays on `ubuntu-latest`, exactly as before.

## Operating it

- Status: `wsl -d Ubuntu -- sudo ~/actions-runner-somark/svc.sh status`, or the repo's
  Settings > Actions > Runners page (Idle / Active / Offline).
- Logs: `wsl -d Ubuntu -- journalctl -u "actions.runner.*" -n 100`; per-job logs are in
  `~/actions-runner-somark/_diag/`.
- Force a runner for every run: set the repository variable `SOMARK_RUNNER` to `laptop` or
  `github` (unset or `auto` restores the automatic choice). A manual run's `runner` input wins
  over the variable.
- Upgrade the runner: re-run step 2. It downloads the newest release (checksum-verified) and
  re-registers under the same name.
- Free disk: Gradle caches live in `~/.gradle` inside WSL; `rm -rf ~/.gradle/caches` is safe and
  only costs one slower build.

## Known limits

- If the laptop sleeps while GitHub still lists the runner as online (a minute or two), a run
  picked in that window queues until the laptop wakes. Re-run it with `runner: github`.
- One runner runs one job at a time, so the unit-test and build jobs run one after the other on
  the laptop instead of side by side. Both are still faster than a cold 2-vCPU hosted runner.
- The runner is scoped to `SomarkLenka/openclaw-node` only. The repo is private, so only
  collaborators' pushes and PRs can run code on the laptop.

## Roll back

Set `SOMARK_RUNNER=github` (instant), or remove the runner:
`wsl -d Ubuntu -- bash -c "cd ~/actions-runner-somark && sudo ./svc.sh stop && sudo ./svc.sh uninstall"`, then delete it on the
Settings > Actions > Runners page and `schtasks /Delete /TN "Somark runner keep-alive" /F`.
