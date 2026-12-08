# Third-party software

Flow's original source code is licensed under the MIT License in [LICENSE](LICENSE). Third-party software keeps its own license terms. This page summarizes direct application dependencies. It is not a complete inventory of transitive dependencies. The pnpm lockfile and Android Gradle files record the dependency trees and versions. Preserve package-specific license and notice files when redistributing the application.

## TypeScript and Windows desktop

| Package | License |
| --- | --- |
| [Google Gen AI SDK](https://www.npmjs.com/package/@google/genai) | Apache-2.0 |
| [Electron](https://www.electronjs.org/) | MIT |
| [electron-updater](https://www.npmjs.com/package/electron-updater) | MIT |
| [active-win](https://www.npmjs.com/package/active-win) | MIT |
| [koffi](https://www.npmjs.com/package/koffi) | MIT |
| [uiohook-napi](https://www.npmjs.com/package/uiohook-napi) | MIT |

The desktop app bundles [Inter](https://github.com/google/fonts/tree/main/ofl/inter) and [Outfit](https://github.com/google/fonts/tree/main/ofl/outfit) WOFF2 font subsets reused from the sibling AiMagic Flow app. Both use SIL Open Font License 1.1. Their full notices are in `apps/desktop/assets/fonts/inter-OFL.txt` and `apps/desktop/assets/fonts/outfit-OFL.txt`.

The Android app also bundles Inter and Outfit under `apps/android/app/src/main/assets/fonts/`; their SIL Open Font License notices are beside the font files.

## Android

| Package | License |
| --- | --- |
| [OkHttp](https://github.com/square/okhttp) | Apache-2.0 |
| [Kotlin Coroutines](https://github.com/Kotlin/kotlinx.coroutines) | Apache-2.0 |
| [JUnit 4](https://github.com/junit-team/junit4) | EPL-1.0 |

The repository also uses build and test tooling declared in `package.json`, `apps/desktop/package.json`, and the Android Gradle files. Their own terms apply. Check the license and notice files supplied by each dependency before redistributing a changed build.
