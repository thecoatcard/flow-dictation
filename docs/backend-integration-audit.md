# AiMagicBackend integration audit

Audited against the backend route and capability contracts on 2026-12-02.

## Endpoint inventory

| Backend endpoint | Desktop | Android | App feature |
|---|---:|---:|---|
| `GET /health` | Yes | Yes | Wake the gateway before a dictation session |
| `POST /auth/login` | Yes | Yes | Request sign-in code |
| `POST /auth/verify` | Yes | Yes | Verify sign-in code |
| `POST /auth/v2/installations/session` | Yes | Yes | Register the dictation installation |
| `POST /auth/v2/installations/refresh` | Yes | Yes | Rotate the installation session |
| `POST /auth/v2/installations/logout` | Yes | Yes | Sign out and revoke the installation |
| `GET /v1/ai/status` | Yes | Yes | Test gateway availability |
| `GET /v1/ai/models` | Yes | Yes | Check enabled dictation operations and model aliases in connection settings |
| `GET /v1/ai/requests/:requestId` | Yes | Yes | Read the server state after an ambiguous or state-only generation response |
| `POST /v1/ai/generate` | Yes | Yes | Cleanup, Ask Flow, and selection commands |
| `POST /v1/ai/live/sessions` | Yes | Yes | Start live transcription |
| `WS /v1/ai/live/connect` | Yes | Yes | Stream PCM audio and receive transcription |
| `DELETE /v1/ai/live/sessions/:sessionId` | Yes | Yes | Best-effort server cleanup on every client close |
| `GET /v1/ai/usage` | Yes | Yes | Account usage summary |
| `GET /v1/ai/usage/events` | Yes | Yes | Account usage event details |

Protected gateway HTTP calls use the installation bearer token. Sign-in, refresh and logout follow their own credential contracts. Inference and live-session creation send an idempotency key and preserve it across the single retry after a 401. Discovery returns operation-specific aliases. The request-status endpoint returns metadata only.

## Capability mapping

The app uses only the backend aliases allowed for the `dictation` product:

| App feature | Operation | Model alias | Optional tool |
|---|---|---|---|
| Cleanup | `dictation_cleanup` | `text_fast` | None |
| Ask Flow | `dictation_ask` | `text_fast` | `google_search` |
| Selection command | `dictation_command` | `text_fast` | None |
| Transcription | `dictation_live` | `live_stt` | None |

## Intentional exclusions

- `POST /v1/ai/stream` is not used. Dictation cleanup and short answers need one final text result, not token streaming.
- `POST /v1/ai/embed` is not used. Flow has no semantic-search feature.
- Direct Google/BYOK code paths remain separate from gateway sessions where supported. Gateway changes do not send local-only settings, history, or exports to the backend.

## Execution paths inspected

| Product area | Owning modules | Evidence |
|---|---|---|
| Sign-in, restore, logout, token rotation | Desktop gateway session manager and main IPC, Android AuthFlow, FlowSettings and GatewayAuthClient | OTP and session contract tests, rotation failure, logout and concurrent refresh tests |
| Foreground app, hotkeys, capture and insertion | Desktop active-window, win-foreground, hotkey, capture, inserter and dictation. Android FlowBubbleService, FlowAccessibilityService, MicRecorder and DictationPipeline | Native module loading on Windows, pipeline and input-state tests. Physical input and focus need device testing |
| Cleanup, formatting, selection edits, Ask and style | Core pipeline, gateway, format, cleanup, command, ask and style. Android GeminiEditor, Formatting, AskMode and CommandMode | Prompt/alias mapping, output guards, raw-text fallback, pending-state lookup and no-replay tests |
| Live transcription | Core gateway and stt, desktop dictation and audio. Android GeminiLiveTranscriber, GatewayProtocol and FinishPolicy | Ticket, hello, audio, transcripts, ready timeout and release. Fixtures simulate provider responses |
| Local records and presentation | Core memory, reminders and history. Desktop stores, settings, overlay and answer window. Android history, memory, reminders, answer card and portability | Store, migration, reminder, history and formatting tests. Desktop overlay exercised in Electron |
| Usage, permissions and packaging | Core usage client, desktop settings IPC, Android usage UI, permission screens and Gradle resources, Electron package and bundler | Authenticated usage parsing, Android lint/APK assembly, Windows Electron smoke, pnpm dependency audit |

## Method and boundaries

Compared both clients to the backend capability policy, inference serializer, request-status projection and live protocol. At loopback, the built core client reached real Fastify discovery and inference routes under a test installation identity. All three text operations passed the backend policy and input validation before a deliberately unavailable provider returned 503. Android's HTTP fixture exercises its real OkHttp transport. A separate live smoke sent a synthetic cleanup through Gemini and confirmed durable success and observed usage in a fresh isolated database. No existing account or database records were used as fixtures.

Desktop and Android history, snippets, settings, clipboard operations, reminders and exports remain local. User, owner, billing, credential inventory, administrative and support-session APIs are outside the dictation product. See [issue tracker](BUG_TRACKER.md), [test coverage](TEST_COVERAGE.md) and [release assessment](FINAL_REPORT.md).
