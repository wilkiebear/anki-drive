# Anki Drive

**Anki Drive** is a lightweight Android Auto media companion app for **AnkiDroid** that lets you review due flashcards hands-free with your phone screen locked/off while updating your real Anki schedule via `FlashCardsContract`.

## Features
- **Android Auto Media Integration (`MediaBrowserServiceCompat` + `MediaSessionCompat`):** Shows up in Android Auto alongside navigation/music and keeps working when your phone is locked.
- **Direct AnkiDroid Schedule Sync (`FlashCardsContract`):** Reads due cards from AnkiDroid and submits real review grades (`Again`, `Hard`, `Good`, `Easy`, `Bury`) directly to AnkiDroid's database.
- **Medical TTS Cleanup:** Strips `<sub>`/`<sup>` and HTML tags cleanly (e.g., `CO<sub>2</sub>` → `CO2`, `Ca<sup>2+</sup>` → `Ca2+`), expands medical symbols (`↑`, `↓`, `→`, `≥`, `≤`, `µ`, `α`, `β`, `°C`, etc.) for speech, and reads only Question & Answer for Basic notes (skipping Extra/Source fields). Decimals and thousands separators (`0.5`, `1,000`) are read as numbers, not split into sentences.
- **Number Ranges Read Naturally:** A hyphen, en dash or em dash between two numbers is read as "to" (e.g., `10-20` → "10 to 20", `2–4 mg` → "2 to 4 mg").
- **Bracketed Text at a Different Pitch:** Text inside `( )` or `[ ]` is read at an adjustable pitch so you can hear that it's an aside. Uses the same voice by default; a separate bracket voice can be chosen.
- **Voice Choice:** Pick the normal voice (and optionally the bracket voice) from the English TTS voices installed on the phone, with a **Preview voices** button.
- **Image & MathJax Skip:** Detects `<img` and MathJax (`\(`, `\[`, `[$]`, `$$`, `[latex]`) cards and buries them until tomorrow, so the rest of the deck keeps flowing (use **Unbury** in AnkiDroid to review them today). Can be turned off in Settings.
- **Bluetooth Audio Keep-Alive:** Maintains a silent audio stream during active sessions to keep Android Auto media focus and prevent Bluetooth head units from clipping the first syllable of TTS.
- **Phone Backup Screen:** Mirrors the live card Question/Answer (scrollable for long cards), stats, and full controls (plus keyboard/clicker shortcuts: `Space`/`Enter`, `1`–`4`, `R`, `S`, `B`).
- **Settings Screen (⚙ on the main screen):** TTS speed (`0.7x`–`1.5x`), the bracket-voice switch, voices, bracket pitch (`0.70`–`1.30`, drag the slider or tap the number to type an exact value), image & MathJax skip, keep screen on, and the error log.
- **Error Log:** Errors, crashes, hangs and unexpected app shutdowns are saved with timestamps under **Settings → Error log**, with **Copy log** and **Clear log** buttons for troubleshooting.
- **Stability Safeguards:** Grades are only sent for the card at the top of AnkiDroid's queue (no repeated cards), AnkiDroid calls time out instead of hanging the session, TTS reconnects if the speech engine dies, and audio focus is handled for calls and navigation prompts.
- **Restricted Control:** Only Anki Drive itself and known media surfaces (Android Auto, system media controls, Bluetooth, Google Assistant) can browse or control the session.

## Steering-Wheel / Android Auto Controls
| State | Control | Action |
| :--- | :--- | :--- |
| **Question** | **Play/Pause** or **Next (`>>`)** | Flip & speak Answer |
| **Question** | **Previous (`<<`)** | Replay Question |
| **Answer** | **Next (`>>`)** | Grade **Good** & advance |
| **Answer** | **Previous (`<<`)** | Grade **Again** & advance |
| **Answer** | **Play/Pause** | Replay Answer |
| **Any** | **Custom Icons** | **Replay**, **Skip** (set aside until tomorrow), **Bury**, **Pause** |

## Setup on Phone
1. Enable **AnkiDroid → Settings → Advanced → Enable AnkiDroid API**.
2. Install the APK, open **Anki Drive**, and grant AnkiDroid database + notification permissions.
3. In Android Auto settings on your phone, tap **Version** 10 times to unlock Developer Settings, then enable **Unknown sources** under the `⋮` → **Developer settings** menu.
4. Optional: tap **⚙** on the main screen to set speech speed, voices and bracket pitch. Use **Preview voices** to hear the result.

## Building from Source
```bash
./gradlew testDebugUnitTest assembleDebug
```
The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. It is also downloadable [here](https://github.com/wilkiebear/anki-drive/releases/latest).
