# Memory.md — UpChord project memory

Durable context for coding agents. This file records decisions and failure
modes that are expensive to rediscover. It is not a changelog. Read
`AGENTS.md` for the repository map, commands, release workflow and
conventions.

## Product identity

- UpChord is an independent, community-driven third-party YouTube Music
  client. Not affiliated with Google, YouTube, Spotify, Discord or Telegram.
- GPLv3. Every dependency must be GPLv3-compatible.
- The repository directory may be named `UpChord`; the product, packages and
  Gradle root project are named `UpChord`.
- Release line at the time of writing: `2.0.x`, versionCode managed by CI
  (`44 + run number`).
- Platforms: Android phone, Android TV, Wear OS remote, web player, browser
  extension, Electron desktop, Go party server.

## Decisions that must not be reopened casually

### Naming

- The user-added HTTP source protocol is always an **addon**, in code, UI and
  docs. Never "Eclipse". Do not rename it.
- UI must feel native on each platform; the web player deliberately replicates
  the Apple Music web player's layout and motion.

### Playback

- Media3/ExoPlayer is the Android player. Audio is progressive by default;
  HLS and DASH support exist because addons and Apple canvas artwork need them.
- FFmpeg decoding is added as the *last* audio renderer so a platform decoder
  wins wherever one exists. The Java half is vendored; `libffmpegJNI.so` is
  built from librempeg, the only FFmpeg line with an AC-4 decoder.
- Automix analysis is split: native DSP extracts features, ONNX models run in
  Kotlin. The ONNX assets stay in `app/src/main/assets` for desktop/release
  hosting but are excluded from the APK and downloaded on first use.
- Bit-perfect USB output is a userspace USB Audio Class path on libusb, not
  Android's mixer. Oboe is built with format/rate conversion compiled out: a
  stream that needs conversion is rejected, not silently converted.
- Watch as speaker is a receiver, like Cast. The phone keeps the queue and
  decides tracks; the watch plays what it is told.

### Listen Together

- Server state is the truth. Devices report their real playhead, but reports
  are only logged; a party is never averaged toward a straggler.
- Time is anchored: `positionMs` plus the server time it was true at
  (`anchorMs`). Clients measure clock offset with ping/pong, keep the sample
  with the smallest round trip, and compute the playhead locally.
- Play and seek are scheduled `JAM_PLAY_LEAD_MS` (default 350 ms) ahead.
- The server clock is monotonic after first read, so an NTP step cannot rewrite
  an anchor under connected devices.
- State is re-stated every `JAM_STATE_HEARTBEAT_MS` (default 5 s).
- No database. Up to five signed-in devices per party. Identity is claimed by
  the client and cannot be verified by the server; the server-issued join
  token is the only server-held proof.

### Web

- No PWA, no service worker, no manifest install, for now.
- Vite + React 19 + TypeScript strict, React Router with lazy routes, Zustand
  for player/queue, TanStack Query for fetches, CSS Modules and Apple Music
  design tokens. No component library.
- Shaka Player handles YouTube SABR and DASH addon streams; a plain `<audio>`
  element handles progressive addon URLs. Both route through one Web Audio
  graph for volume, crossfade and EQ.
- The Kotlin implementation is the specification. Port behaviour faithfully
  before simplifying. Lines that look redundant have more than once been the
  actual fix.
- Probe real responses and save them under `web/fixtures/` before writing a
  parser. A lenient JSON parser turns a wrong envelope into an empty list.
- The extension exists because a page cannot do the required networking and
  sign-in work. Chromium uses direct `externally_connectable`; Firefox uses a
  content-script page relay.
- The dev extension id is pinned by `extension/dev-key/`. The site trusts
  `http://localhost:5173` exactly (`strictPort`).
- Desktop Electron reuses the extension's request handling through a browser
  shim; it needs no extension installed.

## Project memory index (from the web build brief)

These facts were established before the web port and remain reference points:

- Listen Together party server and its sync bugs.
- Lyric clock dates readings by sample time.
- `am-lyrics` is the lyric benchmark.
- `lrc.red` is Bini's backend.
- vivi's YouTube client is InnerTubeX.
- Sources are user-added HTTP addons.
- Say "addon", never "Eclipse".
- UI must feel native.
- Coil inline `ImageRequest` restarts; the same lesson applies to React effects.

## Build and release memory

- `bitchordVersionCode` and `bitchordVersionName` live in the root
  `build.gradle.kts`, shared by phone and watch. The watch is installed and
  updated from the phone APK, so its version must move with the phone.
- `bitchordBetaSuffix` marks a sideloaded test build as a pre-release.
  `AppUpdateChecker.isNewer()` treats any `-suffix` as older than a clean
  release of the same number. Blank it before cutting a real release.
- Flavor `dev` uses `com.serdarkavri.upchord.dev` and can sit beside `prod`
  (`com.serdarkavri.upchord`). `benchmark` is the release build signed with the
  debug key under its own package.
- R8 is deliberately on for release: Compose runs measurably faster when
  optimized. Obfuscation is off; libraries reached by name are kept whole.
- R8 `8.13.23` is pinned in the root build. AGP 8.10.1's bundled R8
  miscompiles the very large `NowPlayingScreen` during debug dexing and ART
  rejects the class with a `VerifyError`. Release dexing was unaffected, which
  is why only dev crashed.
- NewPipeExtractor ships an `org.schabi.newpipe.extractor.utils.Utils` that
  collides with a patched project copy. Debug keeps dex separate and the
  project copy wins; release merges dex and D8 rejects the duplicate. The
  library jar is stripped by `stripNewPipeExtractorUtils`, and its transitive
  dependencies are declared manually.
- `settings.gradle.kts` includes Android modules only when an SDK is present.
  Do not make desktop configuration depend on Android.
- Local secrets: `local.properties` (`LASTFM_API_KEY`, `LASTFM_SECRET`,
  `LISTEN_TOGETHER_SERVER`, `ADDON_AUTH_SERVER`) and `keystore.properties`
  plus the keystore. CI supplies them as repository secrets.
- Addon auth on Android uses hardware key attestation. Desktop cannot, so it
  checks in at `POST /v1/attest-desktop` with a fresh P-256 key and receives a
  token whose `sl` claim is `desktop`. Addons that require the phone refuse it.

## Native memory

- Every shared library links with `-Wl,-z,max-page-size=16384` for Android 15+
  16 KB page kernels.
- The analyzer deliberately does not use `-ffast-math`; its log/mel-adjacent
  arithmetic is tuned against exact IEEE behaviour. The loop-mix renderer does
  use fast-math, where nothing depends on exact IEEE behaviour.
- DST is LGPL and kept as its own library (`upchord_dst`) so it can be
  rebuilt or swapped without touching the rest.
- `upchord_exclusive` exports JNI only through `bitperfect/exports.map`; Oboe
  is static and its symbols must not be exported.

## Known failure modes

- A watch build only pairs with a phone build of the same flavor *and* the same
  signing key. A local prod watch APK will not pair with a CI-signed prod
  phone; release watch APKs must come from CI.
- Web `vite build` fails without `VITE_PARTY_SERVER_URL`. CI supplies a
  placeholder; real deploys use the Pages variable.
- The web app's extension download/version check reads
  `app/public/downloads/extension.json`, written by the extension packaging
  step. Bump `web/extension/package.json` to publish an update.
- `app/src/main/assets/*.onnx` being present does not mean they ship in the
  APK. Packaging excludes `*.onnx` on purpose.
- Audio telemetry proves application-side state only. Do not present it as
  proof of physical hardware behaviour unless that behaviour was measured on
  the hardware.

## Repository hygiene

- No `Co-Authored-By` trailer and no "Generated with Claude Code" line in
  commits or PRs.
- Never commit keystores, `keystore.properties`, `local.properties`, API keys,
  APKs, AABs or build output.
- `.claude/` is local-only. `AGENTS.md` and the per-agent `*.md` files are
  tracked so work from GitHub has the same instructions.
- Keep comments that record measured failure modes; they are part of the
  project's engineering memory.

## UpChord rename (2.0)

- The application id changed from `com.music.bitchord` to
  `com.serdarkavri.upchord`; dev is `com.serdarkavri.upchord.dev` and TV is
  `com.serdarkavri.upchord.tv`. This is a new install, not an upgrade. Existing
  users must export a backup from the old build and import it.
- Kotlin packages, JNI symbols, ProGuard rules, Gradle version properties and
  the Wear OS protocol package moved with the id. A second pass renamed the
  internal names that are neither stored nor exchanged (native libraries, C++
  namespaces, string resource keys, Gradle properties). Preference file names,
  the `bitchord://` track URI scheme, the addon `bitchordAuth` field and proof
  context, Wear capability and Data Layer paths, hostnames and native copyright
  headers keep the old name on purpose; see `docs/UPCHORD_MIGRATION.md`.
- The release key is PKCS#12, alias `upchord`, and lives outside the repository.
  GitHub Actions reads it from `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
  `KEY_ALIAS` and `KEY_PASSWORD`. `app/build.gradle.kts` derives `storeType`
  from the file extension; a PKCS#12 file named `.jks` fails to load.
- Every push to `main` runs `.github/workflows/release-apk.yml`, which builds
  `assembleProdRelease` and publishes `UpChord-<version>.apk` with generated
  release notes. `versionCode` is `44 + run_number`; never reuse a tag for a
  different APK.

## Backup schema 2

- `Backup.BackupFile` now carries `playlists`, `offlinePlaylists` and `queue`.
  The three are nullable: `null` means the file predates schema 2 and the
  device's library is left alone. An empty list is a real empty library.
- Rows are copied whole through `BackupSong`, so playlist order, local file
  URIs and queue metadata survive. A dropped URI or tier would change what the
  row does when played.
- Importing a queue writes the `LastPlayed` restart snapshot only. It does not
  start playback; the next cold start restores it.
- Drive backup still carries settings and listening months. Library sync
  through Drive is not implemented yet.

## GitHub-first workflow (2026-12-13)

- Work is pushed to `serdarkavri/UpChord` and verified by GitHub Actions; the
  maintainer works without a local Android SDK. Release APKs come only from
  `release-apk.yml` on push to `main`. See `AGENTS.md` for the procedure.
- The repository is a fork of `kushagrasinghx/BitChord`. Some runtime and CI
  endpoints still point at upstream: Automix models download from upstream
  `BitChord` releases (`AutomixModels.kt`), Listen Together invite links and
  presence use upstream hosts, `deploy-backend.yml` health-checks
  `api.bitchord.kushagrasingh.in`, and `FUNDING.yml` names the upstream
  author. Changing any of them needs a replacement endpoint first.
- As of this date the repository holds only the four release-signing secrets.
  `LASTFM_*`, `LISTEN_TOGETHER_SERVER`, `ADDON_AUTH_SERVER`,
  `DEBUG_KEYSTORE_BASE64`, `ORACLE_*` and `VITE_PARTY_SERVER_URL` are unset,
  so CI release APKs ship without Last.fm keys, a Listen Together server or
  addon auth, and `deploy-backend.yml` fails on every backend push.
- `feat/ymusic-features` branched before the UpChord rename. It uses
  `com.music.bitchord` packages, application id `com.upchord.app`, version
  1.10.1, and publishes pre-releases tagged `upchord-v1.10.1-<run>` from its own
  `android.yml`. It is a different app id from `main`'s
  `com.serdarkavri.upchord`; the two install side by side and do not update
  each other. It also adds lowercase `memory.md`/`agent.md`, which collide with
  `Memory.md` on case-insensitive filesystems (Android shared storage, Windows,
  macOS). Port its features onto `main` rather than merging it as is.
