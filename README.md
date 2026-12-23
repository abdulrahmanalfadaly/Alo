# Alo

Live speech translation for Android: point the phone at a speaker and follow along in your own language.

- **Tunes itself to the room:** learns the background noise and the speaker's voice level and puts the
  speech threshold between them, boosts soft voices up to +40 dB with a soft limiter, and sends longer
  chunks automatically if recognition falls behind. Nothing to adjust by hand.
- **Works on any phone and mic:** records the raw microphone signal with phone-side processing off
  when the phone allows it; falls back through other microphone modes and sample rates (converting
  to 16 kHz) when it doesn't; switches mode by itself if one gives no sound; uses a plugged-in USB mic
  automatically; warns when the sound distorts or another app takes the mic.
  *Find the best microphone* compares every mode on your phone during the talk and keeps the clearest.
- **Any language to any language:** OpenAI Whisper large-v3 via Groq's free API recognises the
  speech (falling back to large-v3-turbo at the free limit), with a vocabulary hint and the previous
  sentence as context, and a filter for Whisper's silence "hallucinations" in many languages. Audio is
  sent compressed (AAC), about 8× smaller than WAV.
- **Interprets like a person, into one or two languages:** with your own Claude key, Claude reads the
  talk so far and translates each new piece, fixing recognition errors and its own last line as the
  sentence goes on (*Auto* picks Haiku, Sonnet or Opus to match the Speed setting). Its translation
  appears word by word as Claude writes it. Without one, free
  Groq models translate with the last few lines and a running summary of the talk as context.
- **Timing and cost on every line:** how long until the first words and the whole translation
  appeared, how long recognition and translation took, which model
  translated it, and what it cost. *Settings → Usage* adds it up for the session, day, month and all
  time, with the Groq limits you have left.
- **History:** every talk is saved on the phone as it goes, comes back if the app is closed, and can be
  read again, shared or deleted from *History*.
- **Reports:** after each session (and after a crash) the app can upload a report with timings,
  settings and the event log to `diagnostics/` in this repository (public, so anyone can read them),
  or share it from the phone. Only a phone with the owner's token uploads; nobody else's does.
- Works with the screen off (foreground service, restarted if Android closes it) and keeps the screen
  on if you prefer.
- **Updates itself from GitHub**: every push to `main` builds a signed APK and publishes it as a
  release. The app shows *Version X available → Update → Install*.

## One-time setup on the phone

1. Install the APK (allow "Install unknown apps" for your browser/file manager when asked).
2. Open the app → **Settings → Groq → Get a key** → sign in at console.groq.com → *API Keys* →
   *Create API Key* → paste it into the app → **Test**.
3. Optional: **Settings → Claude** for better translations (your own key from console.anthropic.com;
   it is billed by Anthropic, and *Settings → Usage* shows the cost).
4. Optional: **Settings → Reports → GitHub** to upload session and crash reports. **Get a key** opens
   GitHub's token form already filled in; choose only this repository (`Alo`) under
   *Repository access*, then *Generate token* and paste it. Reports go to `diagnostics/reports/`
   and are public. The token can also change the app's code, so keep it on your phone only.
5. Back on the main screen, tap the microphone and allow microphone + notifications.

Tips for a lecture hall or any room with a speaker:
- Point the bottom of the phone (where the mic is) toward the nearest loudspeaker and keep it uncovered.
- In *Settings*, pick what you're listening to (general or lecture) and optionally add names or words
  to expect.
- At your first talk, run *Settings → Find the best microphone* while the speaker is talking.
- The status line shows *Sound: clear / OK / weak*. If it's weak, move closer to a loudspeaker or use
  a clip-on USB-C microphone.

## Free-tier limits (Groq)

Groq's published limits for each Whisper model are about 2,000 requests per day, 2 hours of audio
per hour and 8 hours per day, and every request counts as at least 10 seconds of audio. The
*Balanced* speed keeps chunks around 10 s so little quota is wasted. When the main Whisper model
hits its limit the app switches to the turbo model; translation models fall back the same way.
Check your own key's limits at console.groq.com → Settings → Limits.

## Development loop

```
edit code → raise appVersion → git push → GitHub Actions builds "Version 3.x" → phone: Update → Install
```

- Workflow: `.github/workflows/release.yml`.
- `scripts/release.ps1` can build and publish from the PC instead (same numbering), but it keeps
  a laptop busy for several minutes. It reads the signing key from `keystore.properties` in the
  project or from `%USERPROFILE%\Jum3a-signing-key`.

- Version people see: `appVersion` in `gradle.properties` (3.4 for new features, 3.3.1 for fixes).
  If that version was already released, .1, .2… is added so two releases never share a name.
- Build number = highest released build + 1. It is hidden: it is the Android versionCode (newer
  builds always install over older ones) and ends the release tag (`v2.2-build11`), which
  installed apps read to see whether a release is newer.
- The APK is signed with the key in `keystore/` (git-ignored). GitHub holds a copy in the repo
  secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
  **Back up `keystore/` and `keystore.properties`** — if the key is lost, the phone can't install
  updates over the existing app (you'd have to uninstall first).
- Local build: `./gradlew assembleRelease` (uses Android Studio's bundled JDK as `JAVA_HOME`).
  Because this folder is in OneDrive, which locks files mid-build, build output goes to
  `~/.gradle-builds/Jum3aTranslate/` instead of `app/build/`.
- Run `./gradlew testDebugUnitTest` before pushing. GitHub also runs the tests and renders the
  screens on every push (`.github/workflows/tests.yml`), comparing them with the previous run; that
  never holds up a release.

## Code map

| Path | What it does |
|---|---|
| `audio/AudioCapture.kt` | Opens the best mic mode/sample rate the phone supports, picks USB mics, watches plug/unplug |
| `audio/Resampler.kt` | Converts 48/44.1/32/22 kHz recordings to 16 kHz for Whisper |
| `audio/MicTest.kt` | "Find the best microphone": compares each mode's clarity |
| `audio/Segmenter.kt` | Self-tuning voice detection; cuts speech into chunks at natural pauses |
| `audio/AudioUtil.kt` | Loudness normalisation with soft limiter, WAV encoding |
| `audio/AacEncoder.kt` | Compresses speech to AAC (.m4a) for upload |
| `ai/GroqClient.kt` | Groq API: Whisper transcription, chat completions with token counts, rate-limit headers |
| `ai/ClaudeClient.kt` / `ai/ClaudeInterpreter.kt` | Claude API with prompt caching; the interpreter prompt and its parsing |
| `ai/AsrFilter.kt` | Drops silence hallucinations ("Thanks for watching", "ترجمة نانسي قنقر", …) |
| `ai/Translator.kt` | Claude first, Groq fallback; sentence hold-back, context + running summary, model fallback |
| `session/Engine.kt` | Pipeline: mic → chunks → recognition queue → translation queue → UI; timing, saving, reports |
| `session/Recognizer.kt` | Whisper with model fallback, AAC with WAV fallback |
| `session/TranscriptStore.kt` | Saves each talk as JSON in the app's files; History reads it |
| `session/SessionReport.kt` | The Markdown report of a session |
| `session/TranslateService.kt` | Foreground service so it keeps listening with the screen off |
| `usage/Usage.kt` | Prices, per-call usage, session/day/month/all-time totals |
| `diag/` | Event log, crash capture, report upload to GitHub |
| `update/UpdateManager.kt` | Checks GitHub releases (cached, with ETag), downloads and installs updates |
| `ui/` | Jetpack Compose screens |
