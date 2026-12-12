# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

# Claude.md — UpChord

Read `AGENTS.md` first for the repository map, build commands, GitHub release
workflow and conventions. Read `Memory.md` for decisions and known failure
modes. This file adds only Claude-specific working rules.

## Working rules

- Inspect before editing. Read the surrounding file and the relevant call
  sites; this codebase encodes measured failure modes in comments.
- Keep changes scoped to the request. Do not refactor, reformat or rename
  unrelated code.
- Prefer existing patterns, helpers and dependencies over new ones.
  New dependencies must be GPLv3-compatible.
- Do not delete or shorten existing comments unless the behaviour they
  describe no longer exists.
- Run the relevant tests and build the affected variant before declaring done.
  Report commands run and any pre-existing failures honestly.
- Never commit secrets, keystores, `local.properties`, build output or APKs.
- Every push to `main` publishes a signed release APK. Confirm with the user
  before pushing to `main`.

## Commits and PRs

- No `Co-Authored-By` trailer.
- No "Generated with Claude Code" or similar attribution line.
- Write commit messages that state the change and why, in normal English.
- One concern per commit or PR.

## Language and docs

- Code, comments, docs and commit messages: English.
- The source protocol is an **addon**, never "Eclipse".
- Audio claims must distinguish source metadata, decoder format, internal DSP,
  AudioTrack output, AudioFlinger/HAL state, advertised capability and
  physical endpoint behaviour.

## Environment notes

- `.claude/` is gitignored; session files and worktrees stay local.
  `AGENTS.md` is tracked.
- Android SDK presence controls whether `:app`, `:tv` and `:wearos` are
  included by Gradle. A desktop-only checkout builds without them.
- Use the Gradle wrapper, not a system Gradle.
- Web work uses corepack pnpm from `web/`, Node 22+.
- In this Termux checkout git reports "dubious ownership"; run git as
  `git -c safe.directory="$PWD" ...` or add the path to `safe.directory`.
- `gh` is installed and authenticated; use it to inspect Actions runs and
  releases.
