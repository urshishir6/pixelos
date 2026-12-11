# PIXEL - an AI desk-robot companion for an old Android tablet

Native Kotlin, plain Android Views + Canvas (no AppCompat, Compose, Room, OkHttp or coroutines).
Only two libraries: `androidx.security:security-crypto` (Keystore-backed key storage) and Picovoice Porcupine (wake word).

**Min Android 6.0 (API 23)**, target 34. ~1 GB RAM is plenty. API 23 is the floor because Keystore-backed AES
(for secure API-key storage) does not exist below it.

---------------------------------------------------------------------
## HONEST STATUS - read this first

| Item | Status |
|---|---|
| All source code (≈4,000 lines, 25 files) | Written, complete, no TODO stubs |
| Type-checks against the real Android API 33 (`android.jar`) | **Yes, zero errors** (`tools/check/run_checks.sh`) |
| Time/duration/clock parsing, emotion tags, text chunking, colour blending | **Unit-tested and passing** |
| Voice-command routing (40+ phrases incl. all your examples) | **Tested and passing** with fake device objects |
| Compiled into an APK | **NO.** The build sandbox has no Android SDK and cannot reach Google/Maven/Gradle servers |
| Run on a device or emulator | **NO.** Never executed. Face rendering, audio, wake word, real API calls, performance on your tablet are **untested** |
| Porcupine and security-crypto call signatures | Written from memory of their public APIs; the type-check used stand-ins for these two libraries. If Gradle reports a mismatch there, it is a one-line fix |

Expect a first-run shake-down: first build may need small fixes, and animations/timings may want tuning on your hardware.
I would rather tell you that than claim "tested and working".

---------------------------------------------------------------------
## Get the APK (pick one)

### A. GitHub Actions (no installs; easiest)
1. Create a private GitHub repo and push this folder.
2. Open the **Actions** tab -> "Build Pixel APK" -> wait ~5 min.
3. Download the `pixel-apk` artifact: `app-release.apk` (sideloadable) and `app-debug.apk`.

### B. Android Studio
Open the folder (Hedgehog or newer, JDK 17). Let it sync (it creates the Gradle wrapper), then *Build > Build APK(s)*.

### C. Command line
Install JDK 17 + Android SDK (platform 34, build-tools 34), Gradle 8.9: `gradle :app:assembleRelease`
-> `app/build/outputs/apk/release/app-release.apk`.
(The release APK is signed with the debug key so it can be sideloaded. Don't publish it to a store.)

### Install on the tablet
Copy the APK over (USB / cloud drive / `adb install -r app-release.apk`), tap it, allow "install unknown apps".

---------------------------------------------------------------------
## First-run setup (5 minutes)

1. Launch Pixel -> allow **microphone** and **notifications**.
2. Gear icon -> **AI brain**: choose a provider and paste a key (OpenAI / Anthropic / Gemini).
   Model names are editable; defaults are `gpt-4o-mini`, `claude-haiku-5-5`, `gemini-2.5-flash`. If a provider
   reports "didn't recognise that model", type a current model name from its docs.
3. **Voice**: for a human-sounding voice choose *OpenAI neural voice* (reuses your OpenAI key; model
   `gpt-4o-mini-tts` even changes delivery with Pixel's mood) or *ElevenLabs* (key + voice ID).
   The built-in Android voice works offline but sounds robotic.
4. **Hands-free "Hey Pixel"** (optional but recommended):
   - Create a free account at console.picovoice.ai, copy the **AccessKey** into Pixel.
   - In the console, train a custom wake word **"Hey Pixel"**, platform **Android**, download the `.ppn`,
     copy it to the tablet and pick it with *Choose "Hey Pixel" .ppn file*.
   - Until then the built-in test word "computer" works, or just tap the mic button.
   - Check Picovoice's current free-tier terms for custom-word limits.
5. **Weather**: type your city -> *Find this city* (defaults to Seoul).
6. **Permissions**: grant *battery optimisation exemption* (keeps the wake word alive), and optionally calendar,
   system brightness, and device-admin (only for "lock the screen").
7. Optional: *Kiosk* pins Pixel to the screen; set *Fall asleep after* idle; turn on *Daily briefing*.

Cost control: simple commands never touch the AI; replies are capped at ~700 tokens; only the last few turns are sent.

---------------------------------------------------------------------
## What it does

- **Character**: Canvas-drawn robot face, all 14 requested emotions + neutral, each with its own eye shape, colour, gaze,
  extras (tears, sparkles, "?", anger vein, blush, zzz, thinking dots, listening ring), blinking, gaze wandering, floating,
  breathing, mouth movement while speaking. No image or video assets. 30 fps (15 in battery saver, ~9 asleep).
- **Emotions are causal, never random**: touch -> look at finger; head tap -> happy/playful; eye poke -> surprised then
  embarrassed; mouth tap -> playful; 5+ quick taps -> annoyed; 9+ -> angry; shake -> angry + a funny line
  ("HEY! What are you doing? I'm not a maraca!"); idle -> sleepy then asleep; the AI tags each reply with an emotion.
  Shake uses the accelerometer; if the tablet has none, a **two-finger long-press** does the same.
- **Voice loop**: wake word -> chirp -> record with voice-activity detection -> speech-to-text -> local command OR AI
  (with tool calls) -> neural voice, streamed sentence-by-sentence -> standby. Saying "Hey Pixel" while he talks interrupts him.
  He keeps listening after asking you a question (toggle). Mic mute in the UI, in the notification, and in settings.
- **Local commands (no AI, work offline)**: time, date, volume up/down/set, mute/unmute, brightness, open any app,
  go home, lock screen, play/pause/next/previous, timers, alarms, "remind me to X in 10 minutes / at 8 PM".
- **AI tools**: weather (any city), web/news search, reminders, timers, alarms, to-dos, notes, calendar read,
  remember/forget, device control. Providers: OpenAI, Claude, Gemini behind one interface.
- **Real-time info**: Open-Meteo weather (current + 5-day), time zone aware clock. Search: free Google News headlines,
  or Tavily / Brave for full web search. If offline or a lookup fails, Pixel says so instead of inventing facts.
- **Companion**: daily briefing (greeting, time, weather, reminders, calendar, tech headlines), weather-change
  notifications, optional occasional proactive chatter (daytime only, never mid-conversation).
- **Memory**: SQLite. Facts, history, notes, to-dos, reminders, custom commands. View/delete each item, disable memory,
  clear history, export JSON. API keys are never exported.
- **Offline**: wake word, clock, controls, animations, reminders/timers, memory, simple canned chat (with the built-in voice).
  Weather shows the last cached reading, clearly marked.

---------------------------------------------------------------------
## Android limits you should know (nothing here bypasses security)

- **Background microphone**: Android 9+ blocks mic use by background apps. Pixel runs a *foreground service of type
  microphone* with a permanent notification, which is Android's sanctioned way. On Android 14+ that service can only be started
  while Pixel is on screen, so **open Pixel once after every reboot**. Reminders are re-armed automatically on boot.
  Some manufacturers (Samsung, Xiaomi, Huawei...) kill background apps regardless; exempt Pixel from battery optimisation.
  I cannot promise the wake word survives on every old tablet.
- **Speech-to-text privacy**: wake-word audio never leaves the tablet. For the command itself, Android's recognizer is chosen
  by the system (usually Google, cloud). Choose Whisper if you prefer OpenAI instead. There is no fully offline
  speech-to-text built in.
- **Opening apps** works while Pixel is on screen. With the screen off, Android 10+ may refuse background launches.
- **Media control** sends standard media keys to whichever app has an active media session; "play music" cannot start an
  app that isn't already running one.
- **Lock screen** requires device-admin (only the "force lock" policy, no wipe). **System brightness** requires the
  "modify system settings" grant; without it, brightness applies only while Pixel is on screen.
- **Muting** uses the media stream, so it also silences Pixel's own voice.
- **Reminders** use `setAlarmClock` (exempt from Doze, no special permission) so they fire on time; Android shows a small
  alarm icon in the status bar while one is pending.
- Mouth movement is synthesized, not true lip-sync. "Streaming" TTS is sentence-level, not byte-level.
- **No arbitrary commands**: the AI can only choose from the fixed allowlist in `Device.kt`; there is no shell access.
- Gyroscope is not used; accelerometer is sufficient for shake detection.

---------------------------------------------------------------------
## Project layout (`app/src/main/java/com/pixel/companion`)

| File | Role |
|---|---|
| `PixelCore.kt` | State machine / orchestrator, touch & shake reactions, briefing |
| `Emotion.kt`, `Face.kt` | Emotion manager, expression parameters, themes |
| `PixelFaceView.kt` | Canvas character renderer |
| `WakeWord.kt`, `Stt.kt`, `Tts.kt` | Wake word, speech recognition + VAD, voice output |
| `Llm.kt`, `Tools.kt`, `LocalRouter.kt` | AI providers, tool registry, offline command router |
| `Weather.kt`, `Search.kt` | Open-Meteo, news/web search |
| `Device.kt`, `Reminders.kt` | Android controls, alarms, boot handling |
| `Prefs.kt`, `Db.kt`, `Http.kt`, `Net.kt`, `Notif.kt` | Settings/secrets, SQLite, networking |
| `MainActivity.kt`, `SettingsActivity.kt`, `MemoryActivity.kt`, `PixelService.kt` | UI and service |

Run `tools/check/run_checks.sh` (needs JDK + curl) to repeat the type-check and the 61 logic/routing tests.
