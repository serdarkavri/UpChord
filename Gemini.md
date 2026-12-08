# Gemini.md — UpChord

Read `AGENTS.md` first for the repository map, build commands and conventions.
Read `Memory.md` for durable decisions and known failure modes. This file adds
only Gemini-specific working rules.

## Working rules

- Inspect the existing implementation before changing anything. Trace call
  sites and tests; do not infer architecture from file names alone.
- Keep changes scoped to the request. No unrelated refactors, reformatting or
  renames.
- Preserve existing comments. They often record measured failures and the
  reason a line must stay.
- Do not introduce dependencies unless strictly necessary and GPLv3-compatible.
- Run the relevant tests and build the affected variant before declaring done.
  Do not claim a command passed unless it was run.
- If the environment cannot build a target, say so explicitly and report what
  was verified instead.

## Commits and PRs

- No `Co-Authored-By` trailer and no AI attribution line.
- Commit messages in normal English: what changed and why.
- One concern per commit or PR.

## Language and docs

- Code, comments, docs and commit messages: English.
- The source protocol is an **addon**, never "Eclipse".
- Audio claims must distinguish source metadata, decoder format, internal DSP,
  AudioTrack output, AudioFlinger/HAL state, advertised capability and
  physical endpoint behaviour. Telemetry is not proof of hardware behaviour.

## Environment notes

- `AGENTS.md` and `.claude/` are gitignored here; local agent files stay local
  unless the ignore rule is deliberately changed.
- Android modules `:app`, `:tv` and `:wearos` are included only when an Android
  SDK is present.
- Use the Gradle wrapper (`./gradlew`), JDK 17, Node 22+ and corepack pnpm.
- Never touch secrets, keystores, `local.properties`, APKs or build output.
