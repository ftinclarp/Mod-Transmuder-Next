# MTN-LOGIC-004-GUARD — task brief (persisted for context survival)

HARD RULE — ISOLATION & MEMORY GUARD (violated: agent test run contributed to an OOM that
killed the user's GTNH client; agent also used the user's instance dir for parity tests):

1) NEVER touch ~/minecraft/instances/* (user's Prism/FreesmLauncher instances). All agent runs
   use an owned temp dir: /tmp/mtn-agent/<runid>/ (fresh per run), e.g. gameDir, mods, config.
   launcher-parity-smoke.sh must build its own isolated dir there (copy the 4 MTN jars +
   fabric-api + test mods), NOT use or modify MTN-next/GTNH instances.
2) NEVER use DISPLAY=:0 and NEVER call ./gradlew runClient directly for tests. Only
   scripts/run-headless.sh (xvfb-run, WAYLAND_DISPLAY=, XDG_SESSION_TYPE=x11, ALSOFT_DRIVERS=null).
3) NEVER kill processes you did not start: no pkill -f java|gradle|minecraft|KnotClient|NewLaunch,
   no killall. Start own run in its own process group (setsid), record PID/PGID, kill only that group.
   Do NOT stop/restart user services (llama-server, GTNH server).
4) PRE-FLIGHT GUARD before ANY heavy run (headless selftest, world-driven, parity):
   - abort if any user Minecraft/Prism/FreesmLauncher/NewLaunch/launchwrapper process is alive
     ("user game running; skip automated run"), do not wait/kill;
   - require free RAM >= 6 GiB (free -m / MemAvailable) and free VRAM >= 3 GiB; else abort+report;
   - stop leftover own GradleDaemon before heavy runs (./gradlew --stop) or use --no-daemon;
   - at most one agent client at a time; test client -Xmx2G.
5) Add the guard code into scripts/run-headless.sh and scripts/launcher-parity-smoke.sh; add
   `--check-env` flag; print clear abort reason; update RUNNING_SETUP/TESTS ("never touch user
   instances; agent runs only in /tmp/mtn-agent; abort if user game running; memory guard").
6) Verify: with GTNH running (or simulated) guard aborts; with free memory it runs and headless
   selftest still green; no window on :0; no user instance files modified (git status outside
   repo unchanged). Commit+push; report what changed.

DO NOT start SUBTASK 3 (drops) until the guard is in place and demonstrated.

## Full driver task (accepted state / environment / steps / report)

Acceptance mode is WORLD-DRIVEN:
  scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true
Last commits: 4172798 (+7663916 reports).
launcher-parity: 13/13 GREEN (fabric-api primary).

User env to NEVER touch/kill: GTNH client (FreesmLauncher/NewLaunch, RfbSystemClassLoader),
GTNH server (startserver-java9.sh, lwjgl3ify-forgePatches.jar), user llama-server (port 8085),
user instances under ~/minecraft/instances/* (GTNH, MTN-next, etc).

R1..R4 as above. Preflight abort exit code 42, distinct from test-failure.
--check-env flag prints decision without launching.
Verify: (a) simulate user game alive -> abort exit 42, clear message, do not kill/wait;
(b) free memory -> world-driven selftest GREEN 89/89, 0 FAILURES, 0 SKIPPED, exit 0;
(c) no window on :0 (xwininfo grep empty); (d) no ~/minecraft/instances/* files modified;
(e) --check-env both ways.
Update RUNNING_SETUP.md + TESTS.md (isolation/memory rules, --check-env, /tmp/mtn-agent,
runtimeOnly selftest informational not green).
Commit "scripts: isolation + memory preflight guard (no user instance, no :0, abort on user game)"
and fast-forward push. Do NOT touch layer/transformer/fake-api repos. Do NOT start drops subtask.

EVIDENCE: commands + tail output, log paths under /tmp/mtn-runlogs/, check names + PASS/FAIL lines,
abort demo output with exit 42, headless world-driven selftest count (>=89, 0/0), no :0 window,
user instance untouched, git status clean, commit sha.

REPORT (<=12 lines): STEP: GUARD | DONE | FAIL: <gap>; what changed; guard checks + results;
evidence; commit sha; tree clean; next.
