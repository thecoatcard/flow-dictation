# Build and release

Flow is a Windows and Android application. Releases are currently published manually. This repository does not have a GitHub Actions release workflow.

## Build and verify

Use Node.js 20 or newer, pnpm 9.15.9, Git, and JDK 17. Android builds also require Android SDK platform 35. See [CONTRIBUTING.md](../CONTRIBUTING.md) for development setup.

From the repository root, run the TypeScript checks and build the Windows installer:

```powershell
pnpm install --frozen-lockfile
pnpm test
pnpm typecheck
pnpm lint
pnpm --filter @flow/desktop dist
```

The Windows installer is written to `apps/desktop/release/Flow.Setup.<version>.exe`. Check the output directory for the matching `.blockmap` and `latest.yml`. The Windows auto-updater requires both files.

Build and test the Android app from PowerShell:

```powershell
Push-Location apps/android
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
Pop-Location
```

The debug APK is written to `apps/android/app/build/outputs/apk/debug/app-debug.apk`. Its version name and version code are in `apps/android/app/build.gradle.kts`.

## Prepare a GitHub Release

Desktop and Android versions are independent. Update `apps/desktop/package.json` and `apps/android/app/build.gradle.kts` as appropriate. Increase Android's integer `versionCode` for every Android update. Update the README's release links and versions for each public release.

After building and testing the version:

1. Install the Windows setup program and test startup, microphone access, dictation, update metadata, and uninstall.
2. Install the Android APK on a test device and verify microphone, Accessibility, text insertion, checksum validation, and user-confirmed update installation.
3. Commit the version and README changes to `main`, then push that commit.
4. Create a version tag on the pushed commit and push the tag.
5. Authenticate the GitHub CLI with write access to the repository and publish the release assets.

Example tag commands:

```powershell
git switch main
git pull --ff-only
git add apps/desktop/package.json apps/android/app/build.gradle.kts README.md
git commit -m "Release 0.1.31"
git push origin main
git tag -a v0.1.31 -m "Flow v0.1.31"
git push origin v0.1.31
```

The Android updater recognizes APK assets named `Flow-Android-X.Y.Z.apk` and requires a sibling `.sha256` file. Copy the built APK to its release name and create its checksum:

```powershell
Copy-Item apps/android/app/build/outputs/apk/debug/app-debug.apk Flow-Android-0.1.25.apk
$apk = "Flow-Android-0.1.25.apk"
$hash = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -NoNewline "$apk.sha256" "$hash  $apk"
```

Generate a checksum sidecar for the Windows installer too. The updater uses `latest.yml` and the `.blockmap`; the checksum is provided for people who want to verify the installer download.

```powershell
$installer = "apps/desktop/release/Flow.Setup.0.0.27.exe"
$hash = (Get-FileHash $installer -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -NoNewline "$installer.sha256" "$hash  $(Split-Path $installer -Leaf)"
```

Attach the installer, its checksum, blockmap and update feed, and the versioned Android APK and checksum to the GitHub Release:

```powershell
gh release create v0.1.31 --verify-tag --generate-notes `
  apps/desktop/release/Flow.Setup.0.0.27.exe `
  apps/desktop/release/Flow.Setup.0.0.27.exe.sha256 `
  apps/desktop/release/Flow.Setup.0.0.27.exe.blockmap `
  apps/desktop/release/latest.yml `
  Flow-Android-0.1.25.apk `
  Flow-Android-0.1.25.apk.sha256
```

Use the actual versioned asset names produced by the builds. Confirm the release is public and every required asset is present before announcing it. The Windows updater reads Electron Builder's `latest.yml`. The Android updater checks the latest public GitHub Release for the APK and checksum sidecar.

## Signing and update compatibility

The Windows installer is currently unsigned. The Android APK is an early test build signed with the local Gradle debug key, as documented in [the Android guide](android.md). Android updates must be signed with the same key as the installed APK. Do not commit a signing key to the repository. Moving from the debug key to a production key requires an intentional migration because Android rejects updates signed by a different key.

macOS packaging is configured but untested and unsigned. Linux is not supported.
