# AGENTS.md — UpChord

Canonical instructions for every coding agent working in this repository
(Claude, Gemini, DeepSeek, OpenCode, Codex). Agent-specific files
(`Claude.md`, `Gemini.md`, `Deepseek.md`, `Opencode.md`) add only their own
working rules. `Memory.md` records decisions and known failure modes; read it
before changing playback, build, release or sync code.

## Identity

- Product: **UpChord**, an independent third-party YouTube Music client. GPLv3.
- Repository: `serdarkavri/UpChord`, a fork of `kushagrasinghx/BitChord`.
- Application ids on `main`: `com.serdarkavri.upchord` (prod),
  `com.serdarkavri.upchord.dev` (dev), `com.serdarkavri.upchord.tv` (TV).
  Kotlin packages match the id. C++ namespaces (`bitchord::*`), internal
  preference file names and live hostnames keep the old name on purpose; see
  `docs/UPCHORD_MIGRATION.md`.
- The user-added HTTP source protocol is an **addon**, never "Eclipse".

## Repository map

Platforms share Kotlin code through two Kotlin Multiplatform modules; the web
stack is a separate TypeScript port.

- `shared/` — KMP (Android + JVM): data models, YouTube Music/InnerTube client,
  addon sources, lyrics providers, Listen Together client. A custom
  `jvmSharedMain` source set sits under both `androidMain` and `jvmMain`
  because the default hierarchy gives the two JVM targets no common set.
- `sharedUi/` — KMP Compose UI shared by phone, TV and desktop JVM: theming,
  Haze glass, now-playing screen, lyrics rendering.
- `app/` — Android phone app: Media3/ExoPlayer playback service, crossfade and
  automix, downloads, local library, auth, widgets, backups, Wear Data Layer
  bridge. Compiles `wearos/protocol/` directly as a source dir so phone and
  watch cannot drift. Each phone variant embeds the watch APK of the same
  flavor and build type.
- `app/src/main/cpp/CMakeLists.txt` — the single CMake entry point for all
  native libraries. DSP sources live in root `native/` (analyzer, loopmix,
  ffmpeg, onnxruntime, third_party); `app/src/main/cpp` holds JNI glue, DSD/DST
  decoding and the bit-perfect USB path (`bitperfect/`).
- `tv/` — Android TV app on `shared` + `sharedUi` with TV Material.
- `wearos/` — Wear OS remote and receiver; pairs only with a phone build of the
  same flavor and signing key.
- `web/` — pnpm workspace: `app` (Vite + React 19 player), `extension` (WXT;
  does the networking and sign-in a page cannot), `desktop` (Electron, reuses
  the extension's request handling through a shim), `shared`, plus `fixtures/`
  of captured real responses. The Kotlin implementation is the specification
  for web behaviour.
- `backend/` — Go Listen Together party server: in-memory parties,
  server-anchored clock sync, no database. Protocol and `JAM_*` settings are in
  `backend/README.md`.
- `docs/` — migration notes, lyrics translation pipeline, web build brief.

## Toolchain

- JDK 17. Android `compileSdk`/`targetSdk` 36, `minSdk` 26. NDK and
  CMake 3.22.1+ for native code. Always use the Gradle wrapper.
- `settings.gradle.kts` includes `:app`, `:tv` and `:wearos` only when an
  Android SDK is found (`local.properties` `sdk.dir`, `ANDROID_HOME` or
  `ANDROID_SDK_ROOT`). Without one, only `:shared` and `:sharedUi` configure.
- Web: Node 22+, corepack pnpm, run from `web/`.
- Backend: Go version from `backend/go.mod`.

## Commands

Gradle, from the repository root:

```bash
./gradlew assembleDevDebug                 # phone dev APK (also builds and bundles the watch APK)
./gradlew assembleDevDebug -Pbitchord.bundleWear=false   # skip the watch build
./gradlew testDevDebugUnitTest             # phone unit tests (what CI runs)
./gradlew testDevDebugUnitTest --tests "com.serdarkavri.upchord.playback.audio.DirectAudioStreamingRegressionTest"
./gradlew :tv:assembleDevDebug             # Android TV
./gradlew :wearos:assembleDevDebug         # Wear OS
./gradlew :shared:jvmTest :sharedUi:jvmTest   # KMP JVM-side tests (no Android SDK needed)
./gradlew assembleProdRelease -PupchordVersionCode=44 -PupchordVersionName=2.0.0   # needs keystore.properties
```

The app has an `env` flavor dimension (`dev`, `prod`) plus a `benchmark` build
type, so variant tasks are `testDevDebugUnitTest`, not `testDebugUnitTest`.

Web, from `web/`:

```bash
pnpm install --frozen-lockfile
pnpm dev                     # site on http://localhost:5173 (strictPort)
pnpm dev:ext                 # extension, Chromium; dev:ext:firefox for Firefox
pnpm typecheck && pnpm test  # all packages (vitest)
pnpm --filter @upchord/app exec vitest run <path>   # one test file
VITE_PARTY_SERVER_URL=https://party.example.com pnpm build   # build fails without it
pnpm --filter @upchord/desktop build:app              # Electron app
```

Backend, from `backend/`:

```bash
go build ./... && go vet ./... && go test ./...
go run .
go test -run TestName ./party/
```

## GitHub workflow and releases

Work is pushed to GitHub and verified by GitHub Actions; a local Android SDK is
not required. Releases are produced only by CI.

- `.github/workflows/release-apk.yml` runs on every push to `main` (and on
  manual dispatch). It builds `assembleProdRelease` signed with the release key
  and publishes `UpChord-2.0.<run>.apk` under tag `v2.0.<run>` with generated
  release notes. `versionCode` is `44 + run_number`.
- Any push to `main` therefore ships a release, including documentation-only
  pushes. Group changes before pushing to `main`; use a branch and a PR for
  work in progress.
- `check.yml` runs Android unit tests, the dev APK and Go checks on pushes to
  `main` and on every PR. `tv.yml`, `web.yml` and `desktop.yml` are
  path-filtered. The release workflow does not run tests itself, so wait for
  `Check` on the PR before merging.
- Inspect runs with `gh run list -R serdarkavri/UpChord` and
  `gh run view <id> --log-failed`; releases with `gh release list`.
- The release key is PKCS#12, alias `upchord`, kept outside the repository. CI
  reads `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
  Losing the key makes updates over existing installs impossible.
- Optional build secrets: `LASTFM_API_KEY`, `LASTFM_SECRET`,
  `LISTEN_TOGETHER_SERVER`, `ADDON_AUTH_SERVER`, `DEBUG_KEYSTORE_BASE64`.
  When one is unset, the feature that needs it is built without its endpoint
  or key.

## Conventions

- Inspect before editing; comments in this codebase record measured failure
  modes. Do not delete or shorten them while the behaviour they describe
  exists.
- Keep changes scoped. No unrelated refactors, reformatting or renames.
- Prefer existing patterns and dependencies. New dependencies must be
  GPLv3-compatible and justified for size.
- Run the relevant tests and build the affected variant, locally or in CI,
  before declaring done. Report what was run and any pre-existing failures.
- Audio claims must distinguish source metadata, decoder format, internal DSP,
  AudioTrack output, AudioFlinger/HAL state, advertised capability and
  physical endpoint behaviour.
- Code, comments, docs and commit messages are in English. Commit messages
  state the change and why. One concern per commit or PR. No `Co-Authored-By`
  trailer or AI attribution line.
- Never commit secrets, keystores, `keystore.properties`, `local.properties`,
  APKs, AABs or build output.
