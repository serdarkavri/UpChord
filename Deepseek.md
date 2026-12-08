# Deepseek.md — UpChord

Read `AGENTS.md` first for the repository map, build commands and conventions.
Read `Memory.md` for durable decisions and known failure modes. This file adds
only DeepSeek-specific working rules.

## Working rules

- Analyse the existing implementation before proposing changes. Trace call
  sites and tests; do not infer architecture from file names alone.
- Keep edits minimal and consistent with the surrounding code. Do not mix
  refactors, formatting and functional changes.
- Preserve existing comments. They often record measured failures and the
  reason a line must stay.
- Do not introduce dependencies unless strictly necessary and GPLv3-compatible.
- Verify with the narrowest relevant command first, then the affected build.
  Examples: `./gradlew testDevDebugUnitTest`,
  `cd backend && go test ./...`, `corepack pnpm --dir web typecheck`.
- If a build cannot run in the current environment, say so explicitly and
  report what was verified instead.

## Output rules

- Report findings with exact paths and line references when possible.
- Separate verified facts from assumptions.
- State the commands run and their results.
- Code, comments, docs and commit messages: English.
- The source protocol is an **addon**, never "Eclipse".
- No `Co-Authored-By` trailer and no AI attribution line in commits or PRs.

## Environment notes

- `AGENTS.md` and `.claude/` are gitignored here; local agent files are not
  tracked by default.
- Android modules are included only when an SDK is present.
- Use the Gradle wrapper, JDK 17, Node 22+ and corepack pnpm.
- Never touch secrets, keystores, `local.properties` or build artifacts.
