# WakeCall — Claude calls you

Android app: a wake-up call where Claude talks first, random check-in calls, and a "Call Claude" button.
Uses Claude Haiku 5.5 through the Anthropic API, plus the phone's free built-in speech recognition and voice.

## Get the APK (no Android Studio needed)
1. Make a free GitHub account, then create a new repository called `wakecall` (Private is fine).
2. On a laptop, open the repo page → "uploading an existing file" → drag in EVERYTHING from this folder,
   including the hidden `.github` folder (on Mac press Cmd+Shift+. to show hidden files). Commit.
3. Open the repo's "Actions" tab. A build named "Build APK" starts (about 3–5 min).
4. When it's green, open "Releases" on the repo page and download `app-debug.apk` on your phone.
5. Install it (allow "install unknown apps" for your browser when Android asks).

## Get an API key
console.anthropic.com → sign up → Billing: add a small amount of credit → API Keys → Create key.
Paste it into the app. This is billed separately from your Claude app subscription.

## First-time setup in the app
1. Paste the key, set wake time / check-in hours, edit your responsibilities list, tap "Save & schedule".
2. Tap the three setup buttons: microphone + notifications, full-screen calls, battery saver.
3. Tap "Test: wake-up call in 1 minute", lock the phone, wait.

## Notes
- Wake-up mode: Claude talks first and keeps going until you're clearly awake. Hanging up early or snoozing
  makes it call back (5 min / 3 min). Hold the hang-up button to end the call.
- Speech recognition needs the Google app on your phone.
- Xiaomi / Samsung / Huawei battery savers can block alarms: also set WakeCall to "No restrictions" in battery settings.

## Athena Desk (Windows)
`desktop/` — a single .exe for the PC: chat with Athena (Gemini free or Claude Haiku) plus the phone's plan, logs and week report.
It talks to the phone only through the Notion WakeCall page: it reads the live-state box and writes WAKECALL-UPDATE blocks into the inbox
(after you confirm each change). Settings live in `%APPDATA%\AthenaDesk`. Built by `.github/workflows/desktop.yml`.
