# Alo — handover for Claude

Written 2026-12-16 so that Claude in another account can carry on; updated 2026-12-23. Read this
first, then `README.md`. Everything here is current as of Version 3.6.2.

## 1. What the project is

**Alo** (formerly "Jum3a Translate") is an Android app for **live speech translation**: the phone
listens to a speaker and shows a running translation in the user's language. It started as a
Friday-sermon (khutbah) translator for Malay → English/Arabic; since Version 2.x it is a general
"any language → any language" live interpreter with a brand of its own. All religious / Jum'ah
texts have been removed on purpose.

- Owner: Abdulrahman (GitHub `abdulrahmanalfadaly`). They use it on their own phone.
- Project folder on the PC: `C:\xampp\htdocs\Projects\Personal\Alo`
- Public repo: `github.com/abdulrahmanalfadaly/Alo` (branch `main`), renamed from `jum3a-translator`.
  **Never create a new repo under the old name** (see §3).
- The app's reports go to `diagnostics/reports/` in this public repo (`diagRepo`, since 2026-12-23,
  Abdo's choice). The older private `abdulrahmanalfadaly/alo-diagnostics` still holds the copies
  made before that.
- **The repo is public**, so nothing secret may ever be committed (see §6).

### How it works (one paragraph)

The app records the microphone (`audio/AudioCapture.kt`), tunes itself to the room
(`audio/Segmenter.kt` finds the speech threshold between the noise floor and the voice level), cuts
speech into pieces, compresses them to AAC (`audio/AacEncoder.kt`), sends them to **Groq's Whisper**
for recognition (`session/Recognizer.kt` + `ai/GroqClient.kt`, with `ai/AsrFilter.kt` dropping
Whisper's silence hallucinations), then translates with either **Claude** (`ai/ClaudeInterpreter.kt`
+ `ai/ClaudeClient.kt`, used when the user has entered a Claude key; its reply is streamed word by
word) or **Groq LLMs**. `ai/Translator.kt` chooses between them and falls back to Groq if Claude
fails. `session/Engine.kt` is the pipeline and holds the transcript; `session/TranslateService.kt`
is the foreground service so it keeps running with the screen off. `session/TranscriptStore.kt`
saves each talk for History, `usage/Usage.kt` adds up cost, and `diag/` holds the event log, crash
capture and report upload. `update/UpdateManager.kt` checks GitHub Releases and installs updates. UI
is Jetpack Compose: `ui/MainScreen.kt`, `ui/SettingsScreen.kt`, `ui/HistoryScreen.kt`,
`ui/LanguagePicker.kt`, `ui/Theme.kt`, `ui/TextChange.kt` (typing/highlight animation of the changed
sentence). `App.kt` has `Graph`, the simple dependency holder (`http`, `settings`, `diag`, `usage`,
`groq`, `claude`, `transcripts`, `reports`, `engine`, `updates`).

## 2. Where things stand

- **Latest release: Version 3.6.2** (tag `v3.6.2-build25`, asset `Alo-3.6.2.apk`, 2026-12-23).
  `appVersion` in `gradle.properties` is still 3.6; the release workflow added the `.1` and `.2`.
- What changed since 3.1 (the release notes have the detail):
  - **3.1.1, 3.2** (2026-12-16): dark icon background, then the new logo.
  - **3.3**: timing and cost on every line, Usage, History, session and crash reports, Claude model
    "Auto", AAC upload, tests and screen comparison on GitHub, Dependabot.
  - **3.4**: saved keys encrypted with the Android Keystore; the whole pipeline is unit-tested.
  - **3.5**: Claude's translation appears word by word.
  - **3.6**: faster recognition, less Claude cache waste and better language detection, all from the
    first reports sent by the phone.
  - **3.6.1**: same app, but it checks for updates under the new repo name.
  - **3.6.2**: newer Gradle, Kotlin, Compose and OkHttp; not yet tried on a phone.
- **Phone checks:** the user tests on their phone. Its reports show that 3.6 fixed the recognition
  delay (median 3.9 s to 1.75 s, from only 11 pieces on 3.6); the Claude cache change hasn't been
  seen working yet. Claude has only seen the screens through the screenshot test (§5).
- Unit tests: 84 (`AsrFilter 8, ClaudeClient 9, Translator 29, Resampler 4, Segmenter 10, Engine 2,
  TranscriptStore 4, ClaudeModel 1, SettingsStore 3, TextChange 4, Usage 4, Screens 6`). The Screens
  suite is skipped unless `SCREENSHOTS` is set.

### Current design (Version 3)

- Theme (`ui/Theme.kt`): near-monochrome dark scheme on deep slate (`Ink = #10141B`), background
  gradient with a faint warm glow (`Modifier.appBackground()`), gold (`#D5AC37`) **only** on the
  logo, the mic button, the live ring, the chosen-language check. Primary colour is off-white
  ("Paper"), so Material buttons/switches/segmented controls come out neutral, not gold.
- Home: wordmark top-left (`Wordmark()`), settings gear, and a ⋮ menu (History, Send report; also
  Share and Clear when there is a transcript). Empty state = just the logo, no text. Bottom dock =
  language pill `[From] ⇄ [To]` while idle, live status (`Hearing speech · 4s`, sound quality, mic
  info) while running, and one round mic button (gold when idle, dark with a gold glow that follows
  the voice level when live). The session's cost shows in the dock while running, and each line can
  show its timing, model and cost (*Settings → Timing*). Banners above the transcript for "Add a
  Groq key", microphone permission, a crash report, updates, errors.
- Language picker: `ModalBottomSheet` with search (`LanguageSheet`).
- Settings: `LargeTopAppBar`, grouped rounded cards (Translation, Services, Usage, Microphone,
  Display, Updates, Reports, Advanced), rows with chevrons opening dialogs (`KeyDialog`,
  `ChoiceDialog`), **no descriptions anywhere**. Settings slides in/out (`AnimatedContent` in
  `MainActivity.kt`).
- Logo (since 3.2): two linked speech bubbles, gold and blue, with a star where they meet (the
  generated assets are in `app/src/main/res/drawable-*/`:
  `ic_launcher_foreground`, `ic_launcher_monochrome`, `ic_notification` per density, and
  `drawable-nodpi/ic_logo.webp` 640×429 for in-app use). Adaptive icon background is `#10141B`.

## 3. Decisions already made (don't re-open)

| Decision | Why |
|---|---|
| App name **Alo**, no religious content or Jum'ah wording anywhere | user rebranded; "it's not about الجمعة anymore" |
| `applicationId` stays `com.jum3a.livetranslate`; `rootProject.name` stays `Jum3aTranslate` | a different `applicationId` could not update the installed app; `rootProject.name` only names the build output folder |
| The old repo name `jum3a-translator` must **never be used for a new repo** | every app up to 3.6 (not 3.6.1) checks for updates at the old name and gets here only through GitHub's rename redirect; a new repo with that name would cut them off. GitHub builds use the repo's current name, so later releases check `Alo` directly; `updateRepo` in `gradle.properties` only matters for PC builds |
| Releases are built by **GitHub Actions**, not the PC | PC build took ~6 min and made the laptop scream; `scripts/release.ps1` exists but run it only if asked |
| GitHub runs the unit tests and renders the screens on every push to `main` and every pull request (`tests.yml`, since 3.3), **separately from the release** | user chose fast builds: `release.yml` doesn't wait for the tests, so a failing test does **not** stop a release. Still run them on the PC before pushing to `main` |
| Human version numbers ("Version 3.1"), hidden build number only at the end of the tag (`v3.1-build17`) | user hated "Build 9, Build 10…"; the app parses the build number to order releases |
| Dark theme stays; gold is an accent only; background must have depth, not flat black | user feedback 2026-12-14/15 |
| **No explanation / helper text in the UI**, ever | user said it "a million times" |
| Claude prompts stay **minimal**: one short sentence per behaviour, trust the model | standing rule, repeated by user; long rule lists made translations worse |
| Claude's own remarks (non-translation) go in `[brackets]`; the UI shows them grey italic | user request 2.5 |
| Typing effect animates only the changed sentence; whole-paragraph fade if most of it changed | user request 2.5 (`ui/TextChange.kt`) |
| `TalkType` is only GENERAL and UNIVERSITY (shown as "Lecture"); KHUTBAH/KULIAH removed, old saved values fall back to GENERAL | rebrand |
| Speed modes FAST / BALANCED / ACCURATE are real pipeline settings (`Pace` enum: segment lengths and pause thresholds) | 2.4 |
| Multiple queued ASR pieces are merged into one Whisper request (up to 28 s) | fixed the "Recognising…" pile-up and Groq rate-limit hits in 2.5 |
| Screenshot tests (Robolectric + Roborazzi) exist for checking the UI; they only run with the `SCREENSHOTS` env var set, on the PC or in `tests.yml`, which compares them with the last good run on `main` | user tests on phone; this lets Claude see the screens without an emulator |

## 4. How the user wants you to work

- **Ship fast, trust yourself.** Quotes: "i am in a hurry", "leave the testing for me, TRUST
  claude please and let it cook". Don't ask many questions; make the sensible choice and ship.
- **They test on the phone.** Don't spend time on emulators or manual testing. Do run the unit
  tests (and the screenshot render when you touched UI) before pushing.
- **Minimal prompts for the translator's Claude.** When a feature needs Claude to do something,
  add the shortest sentence that makes it possible and nothing more. Re-read and cut before pushing.
- **UI: controls and 1–3-word labels. No sentences.** No hints, no "first time only…", no
  descriptions under settings. Native-app feel, simple and classy.
- **Edits go to `main` without asking each time** (standing green light, 2026-12-23): work on a side
  branch from the latest `main`, merge once the tests pass, and the user tests the published version
  on their phone. Leave their PC folder alone. To undo a bad version, publish a new one with the old
  code: a phone that installed the bad one keeps it until it gets a newer build.
- **Every push to `main` is a release** the phone will offer, and so is merging a pull request. Only
  changes limited to `.md` files or `scripts/` don't release. Bump `appVersion` first (minor for
  features, patch for fixes). Commits that must not release: add `[skip ci]` to the message (for a
  pull request, to the merge commit's message); this skips the tests too.
- They often send a screenshot or an image with a two-word instruction ("change", "fix that").
  Work out the intent from context and act.
- Keep replies short and plain; they don't want long explanations either.

## 5. Daily workflow (exact commands)

Everything below is PowerShell from the project folder.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

**Run the unit tests** (before every push to `main`; GitHub's run doesn't hold up the release):

```powershell
.\gradlew.bat testDebugUnitTest --console=plain -q
```

Results: `app\build\test-results\testDebugUnitTest\*.xml`. If the project folder is inside OneDrive,
build output goes to `%USERPROFILE%\.gradle-builds\Jum3aTranslate\` instead.

**Render the screens as PNGs** (only after UI changes; first run downloads Robolectric):

```powershell
$env:SCREENSHOTS = "C:\some\folder"; .\gradlew.bat testDebugUnitTest --console=plain -q
```

Produces `1_home.png … 6_language_sheet.png` from `app/src/test/.../ui/ScreensTest.kt`. Look at
them (Read the PNGs) and fix what's wrong before shipping. The test renders `HomeContent(...)`
with fake `EngineState`/`Meter`/`AppSettings`, plus `SettingsScreen` and `LanguageSheet`.

On GitHub, the *Tests* run's summary lists which screens changed, and its `screenshots` and
`screenshot-diffs` artifacts hold the pictures.

**Release:**

1. Raise `appVersion` in `gradle.properties`.
2. Write the commit message to a file **without BOM** and commit with `-F` (so the message is
   clean on GitHub; it becomes the release notes):
   ```powershell
   [IO.File]::WriteAllText($f, $msg, (New-Object Text.UTF8Encoding $false)); git commit -F $f
   ```
   Message style: first line `Version X.Y: short title`, then a few plain bullets. End with the
   `Co-Authored-By:` line your session's attribution rules give you.
3. `git push origin main`.
4. Watch the build: `gh run list --limit 1`, then `gh run watch <id> --exit-status`
   (takes 2–3 min). Confirm with `gh release list --limit 1` and
   `gh release view <tag> --json assets --jq '.assets[] | "\(.name) \(.size)"'` (run that one in
   Bash/Git Bash; the PowerShell quoting of `--jq` breaks).
5. Tell the user the version is live; the phone will offer the update.

Release tag format: `v{appVersion}-build{N}`, N = highest released build + 1 (CI computes it).

## 6. Security rules (hard rules)

- **Never commit** `keystore/`, `keystore.properties`, `*.jks`, `*.keystore`, `*.apk`
  (all in `.gitignore`). The repo is public.
- **Never regenerate the signing key.** It is the only key that can update the installed app.
  Backups: `C:\Users\abdul\Jum3a-signing-key` on the PC, and the **private** repo
  `abdulrahmanalfadaly/jum3a-signing-key`. Never make that repo public.
- Signing on GitHub uses Actions secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
  `KEY_PASSWORD`. Never print or echo them.
- **Keys** (Groq, Claude, and the GitHub token for reports) are entered on the phone in Settings and
  stored there, encrypted with the Android Keystore (`settings/KeyCipher.kt`). Never hardcode
  a key, never ship a default Claude key in the APK, never ask the user to paste keys into chat.
- Reports are **public** in `diagnostics/` (Abdo chose this on 2026-12-23, knowing they hold the
  speech text). Report uploads are commits to `main` marked `[skip ci]`, and both workflows ignore
  `diagnostics/**`, so they never publish a release. Never put keys in a report.
- Don't accept third-party licence terms on the user's behalf; don't flip security toggles; don't
  stop a build the user has running.

## 7. Tech facts you'll need

- Kotlin 2.5, AGP 9.5, Gradle 9.9, Jetpack Compose (Material3, BOM 2026.12.00), minSdk 26,
  compileSdk 37.1, targetSdk 36, OkHttp 5.5, org.json. Tests: JUnit 4, Robolectric 4.18.1, Roborazzi 1.82.0
  (versions in `gradle/libs.versions.toml`).
- `gradle.properties`: `appVersion`, `updateRepo`, `diagRepo`, 3 GB heap, build cache on.
- `settings/Settings.kt`: `AppSettings` data class (apiKey, claudeKey, claudeModel, talkType,
  from/to/to2, notes, pace, mic settings, fontScale, showMalay (= show original text), keepScreenOn,
  autoUpdateCheck, showTiming, githubToken, autoSendReports, …). `SettingsStore` exposes `state:
  StateFlow`, `value`, `update {}`, `reset()`. `settings/Languages.kt`: `Languages.all`, `AUTO`,
  `find(code)`, `phone()`.
- `session/Engine.kt`: `EngineState(running, micInfo, lastBoostDb, error, notice, micHint, aiNotice,
  entries, sessionStarted)`, `Entry(id, time, durationMs, asr, source, text, text2, lang, edits,
  status, error, timing)`, `LineTiming` (each step's times, models, cost), `EntryStatus`
  QUEUED/TRANSCRIBING/TRANSLATING/WAITING/DONE/FAILED, `Meter(db, thresholdDb, speaking,
  capturingMs, noiseDb, voiceDb)`. Public: `state`, `meter`, `start()`, `stop()`, `clear()`,
  `retry(id)`, `dismissError()`, `exportText()`, `report()`.
- `session/TranscriptStore.kt`: one JSON file per talk in the app's `files/sessions`; a talk less than
  an hour old comes back when the app reopens. `usage/Usage.kt`: Claude prices are written in
  `Prices`, so update them when prices or models change.
- `update/UpdateManager.kt`: `UpdateState` Idle/Checking/UpToDate/Available/Downloading/Ready/
  Failed; `check(userInitiated)`, `download(release)`, `install(context)`, `dismiss()`.
  Downloads are named `alo-build-N.apk`.
- Claude models offered in Settings: Auto (default), Opus 5.5, Sonnet 5.5, Haiku 5.5 (`ClaudeModel`
  enum, ids `claude-opus-5-5` etc.). Auto follows Speed: Fast → Haiku, Balanced → Sonnet,
  Accurate → Opus.
- Claude's prompt cache: only full 10-line blocks of the talk are cached (`talkBlocks`); the
  unfinished block goes with the new speech.
- The Claude system prompt lives in `ClaudeInterpreter.system` and is deliberately 3–4 sentences.
- Icons are generated by a Python/PIL script from a transparent PNG/WebP of the mark: find the
  bounding circle, scale so its radius is 33 dp in the 108 dp adaptive canvas, write WebP per
  density, white silhouette for `ic_notification` (22 dp wide in 24 dp), and `ic_logo` at 512 px
  tall. Rewrite that script if the logo changes again (it was in a temp folder, not the repo).
- Window background `#10141B` is also in `res/values/themes.xml` (`Theme.Alo`) so the splash
  matches.

## 8. Known gaps / ideas for what's next

Nothing is blocked. Likely next requests, in rough order of what the user cares about:

1. **Claude cache on the phone**: check in the next report made with a Claude key that the cache is
   read more than it is written.
2. Launcher may cache the old icon; a reboot fixes it. Not a code issue.
3. Translation quality / prompt tweaks: keep them minimal (see §4).
4. Possible user asks seen before: more languages, better Malay recognition, Groq free-quota
   handling, export formats. None promised.

## 9. Memory notes to recreate in the other account

Claude Code's per-project memory in this account holds three notes; recreate them (short) so the
rules survive:

- **release-versioning** — human version numbers, bump `appVersion` per release, GitHub builds,
  don't run `release.ps1` unless asked, `[skip ci]` for non-release pushes.
- **user-working-style** — ship fast, trust Claude, user tests on phone, always run
  `testDebugUnitTest` before pushing (GitHub runs it too, but doesn't hold the release), minimal
  Claude prompts, commit with `-F` file without BOM, never put keys in app or repo.
- **ui-no-explanations** — no helper text, 1–3-word labels, gold as accent only, background with
  depth, native-app feel.
