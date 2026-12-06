# Anki Drive

**Anki Drive** is a lightweight Android Auto media companion app for **AnkiDroid** that lets you review due flashcards hands-free with your phone screen locked/off while updating your real Anki schedule via `FlashCardsContract`.

## Features
- **Android Auto Media Integration (`MediaBrowserServiceCompat` + `MediaSessionCompat`):** Shows up in Android Auto alongside navigation/music and keeps working when your phone is locked.
- **Direct AnkiDroid Schedule Sync (`FlashCardsContract`):** Reads due cards from AnkiDroid and submits real review grades (`Again`, `Hard`, `Good`, `Easy`, `Bury`) directly to AnkiDroid's database.
- **Medical TTS Cleanup:** Strips `<sub>`/`<sup>` and HTML tags cleanly (e.g., `CO<sub>2</sub>` → `CO2`, `Ca<sup>2+</sup>` → `Ca2+`), expands medical symbols (`↑`, `↓`, `→`, `≥`, `≤`, `µ`, `α`, `β`, `°C`, etc.) for speech, and reads only Question & Answer for Basic notes (skipping Extra/Source fields).
- **Session-Only Image & MathJax Skip:** Detects `<img` and MathJax (`\(`, `\[`, `[$]`, `$$`) cards and skips them in-memory for the current drive only—leaving them due on phone/PC Anki.
- **Bluetooth Audio Keep-Alive:** Maintains a silent audio stream during active sessions to keep Android Auto media focus and prevent Bluetooth head units from clipping the first syllable of TTS.
- **Phone Backup Screen:** Mirrors the live card Question/Answer, stats, TTS speed slider (`0.7x`–`1.5x`), and full controls (plus keyboard/clicker shortcuts: `Space`/`Enter`, `1`–`4`, `R`, `S`, `B`).

## Steering-Wheel / Android Auto Controls
| State | Control | Action |
| :--- | :--- | :--- |
| **Question** | **Play/Pause** or **Next (`>>`)** | Flip & speak Answer |
| **Question** | **Previous (`<<`)** | Replay Question |
| **Answer** | **Next (`>>`)** | Grade **Good** & advance |
| **Answer** | **Previous (`<<`)** | Grade **Again** & advance |
| **Answer** | **Play/Pause** | Replay Answer |
| **Any** | **Custom Icons** | **Replay**, **Skip** (session), **Bury**, **Pause** |

## Setup on Phone
1. Enable **AnkiDroid → Settings → Advanced → Enable AnkiDroid API**.
2. Install the APK, open **Anki Drive**, and grant AnkiDroid database + notification permissions.
3. In Android Auto settings on your phone, tap **Version** 10 times to unlock Developer Settings, then enable **Unknown sources** under the `⋮` → **Developer settings** menu.

## Building from Source
```bash
./gradlew testDebugUnitTest assembleDebug
```
The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
