# Dictation test coverage

| Check | Coverage |
|---|---|
| Core unit and protocol suite | 237 cases. Includes generation payloads, bearer refresh, idempotency, request-state lookup, lost HTTP responses, raw-text fallback, transcripts, usage counters and live ticket release. |
| Desktop suite | 92 cases. Includes startup, session rotation, logout racing with refresh, account switching, hotkeys, reminder scheduling, history, settings and overlay placement. |
| Android JVM suite | 117 cases across 13 suites. Includes a loopback OkHttp generation returning 202 followed by a scoped status read, auth and usage parsing, live frame shapes, formatting and language behavior. |
| Android build | testDebugUnitTest, assembleDebug and lintDebug succeeded with JDK 17 and the Android SDK. Lint reported 0 errors and 67 warnings. |
| Desktop build | Workspace lint, TypeScript checks and both build targets. The packaged dependencies for hotkeys and Win32 foreground detection loaded under Electron 43.8.13. The real Electron overlay passed its fade and reveal smoke test. |
| Cross-repository contract | Built desktop/core client against loopback Fastify status, model discovery and inference handlers. Cleanup, Ask with search and command all passed policy and input validation and received the expected unavailable-provider response. The loopback installation identity was injected. |
| Live provider | A separate shared smoke ran the built dictation_cleanup client through the gateway to Gemini. The isolated database recorded success and observed usage. |
| Packaging and advisories | The full pnpm audit, including development dependencies, reported no known advisories. Windows x64 unpacked packaging succeeded. Inspection of its ASAR found the compiled entry point and native dependencies and confirmed that compiled tests were excluded. |

Physical microphone audio, third-party text insertion, installed Android Keystore and accessibility permissions, macOS/Linux foreground helpers, signed installers, auto-update delivery and sustained production load require platform or release-environment testing. Synthetic checks do not establish tuning, latency, paid-provider availability or email delivery.
