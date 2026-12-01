# Privacy and data handling

Flow has no project-operated server or user account. The apps contact Google Gemini to perform AI features and GitHub to check for and download updates. Use of those services is subject to their terms and privacy policies.

## Content sent to Google

When you dictate, microphone audio is streamed directly from the device to Google's Gemini API for transcription. Flow does not save audio. The recognized words are sent to Gemini for cleanup when cleanup is enabled.

Other requested features may send additional content:

- Windows Command Mode and Android edit-by-voice send the selected text and spoken edit instruction.
- On Windows, the focused application's window title is sent as a spelling hint when the corresponding setting is enabled.
- “Learn style” sends the writing samples you select for that one request.
- Android Ask can send saved notes and reminders with a question when **Let Ask read my notes and reminders** is enabled.

Your API key is sent to Google with API requests. Google account settings and the applicable Google API terms determine billing and provider-side data handling.

## Content stored on the device

The API key is encrypted using Windows-backed Electron `safeStorage` on Windows and Android Keystore on Android. The app stores settings, usage data, personal dictionaries, snippets, writing preferences, and other app state locally.

Dictation history stores the final text of up to 300 dictations on the device. It can be disabled and cleared in the app's History settings. History is stored locally and is not encrypted by Flow. Android notes and reminders are stored on the device. Android settings let you control whether Ask includes them in a request.

The Windows debug log stores timings and redacted error details. It does not store audio or transcripts. The Android app does not send diagnostic logs to a Flow server.

Exported backups you choose to share are your responsibility to store and handle safely.

## Updates and network requests

Windows checks GitHub Releases after startup and once per day, then downloads a newer installer and applies it when the app quits. Android checks GitHub Releases for a newer APK and matching SHA-256 checksum, downloads the APK over HTTPS, verifies the checksum, and requests confirmation from Android before installation.

The app has no project analytics or crash-reporting service configured. Web search may be used for current answers through the Gemini feature. External services can process connection metadata as part of their normal operation.

## Permissions

Microphone access is used while recording. Windows uses a global keyboard hook and can read the focused app and, when enabled, its window title. Android uses microphone access, Accessibility to interact with the focused text field, and overlay permission for its floating microphone. Android also uses notifications and alarms for reminders when enabled. See [the Android guide](android.md) for permission details.

For a security issue, follow [SECURITY.md](../SECURITY.md). Do not post API keys, transcripts, or private screenshots in a public issue.
