# Dictation audit issue tracker

Reproductions use synthetic transcripts, mocked bearer tokens and loopback fixtures.

| ID | Severity | Cause and reproduction | Fix and proof | Status |
|---|---|---|---|---|
| FD-01 | Medium | After an HTTP ticket is issued, abandon the socket handshake, let setup time out or close normally. The old clients closed only the socket and left the backend session to expire. | Core gateway and Android GeminiLiveTranscriber release the server ticket on local close and failed setup. Desktop timeout and close tests cover the cleanup call. | Fixed |
| FD-02 | High | Return HTTP 200/202 with a request state and no text, or 409 with OUTCOME_UNKNOWN. Core previously treated a state-only response as empty text. Android could retry Ask with a different payload and key. | Look up the request state once using bearer authentication. Both clients suppress automatic regeneration on ambiguous responses. Android loopback and core regression tests check method, ID and result. | Verified |
| FD-03 | Medium | Advertise gateway availability while the dictation model alias or individual operation is disabled. The connection check previously reported success from the general status alone. | Desktop checks cleanup/live aliases and Android displays enabled features from the operation list. Gateway discovery tests and Fastify contract check exercise the change. | Verified |
| FD-04 | High | Finish a token refresh after signing out or switching installations. An old callback could repopulate or overwrite stored credentials. | Scope desktop refresh writes and authenticated clients to their session. Android token-provider and persistence callbacks check the bound installation. Concurrent desktop logout and account-switch tests pass. | Fixed |
| FD-05 | Medium | Run Android lint with minimum API 26. Both base theme variants used an API 29 attribute. | Move forceDarkAllowed into day/night API 29 resources. APK assembly and lint pass. | Verified |
| FD-06 | High | Install the previous desktop dependency tree. Registry audit reported known advisories in production dependencies pulled in by active-win, including critical findings in cross-spawn. | Move to the successor package get-windows, keep the native Windows foreground implementation, and update affected transitive dependencies. Check native imports, Electron runtime and dependency audit. | Verified |
| FD-07 | Low | Run workspace lint with Android build output present. Generated files entered lint scope and existing comma expressions and an unused binding broke lint. | Ignore generated Android build output. Use explicit statements in format and memory code. Workspace lint, typecheck and tests pass. | Verified |

"Fixed" marks behavior with incomplete platform-specific runtime coverage. FD-01 still requires an Android device cutover test. FD-04 still requires Android Keystore instrumentation across logout and rotation.
