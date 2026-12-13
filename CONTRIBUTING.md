# Contributing

Thanks for taking a look. This is a small, deliberately dependency-light Android
app, and contributions that keep it that way are the most welcome.

## Getting set up

1. Install Android Studio (the version shippping AGP 9 / JDK 25 is required —
   `compileSdk` is 37 and `minSdk` is 24).
2. Clone the repository and open the root folder in Android Studio.
3. Let Gradle sync. No API keys, accounts or configuration files are needed:
   the app talks to no backend, has no analytics and no crash reporting.
4. Run the `app` configuration on a device or emulator (API 24+).

`debug` builds keep every ABI, so an x86_64 emulator works out of the box.
Release builds are filtered to `arm64-v8a` and `armeabi-v7a` only.

## Building a release locally

Release builds are **unsigned** unless you supply your own key. Copy
[`keystore.properties.example`](keystore.properties.example) to
`keystore.properties` and fill it in. That file is git-ignored.

```bash
./gradlew app:assembleRelease   # universal APK
./gradlew app:bundleRelease     # .aab for Play
```

When building a release by hand, pass the version explicitly so it matches the
tag and the version-code formula used by the automated release:

```bash
./gradlew app:assembleRelease -PversionName=1.2.3 -PversionCode=1002003
```

Never commit `keystore.properties`, a `.jks`, or any file containing a
password. If you ever do, treat the key as compromised and rotate it — git
history is effectively public once pushed.

## Publishing a release

Releases are built and published by
[`.github/workflows/release.yml`](.github/workflows/release.yml) when a version
tag is pushed. The tag is the source of truth for both the name and the code:

```bash
git tag v1.2.3
git push origin v1.2.3
```

The workflow:

- computes `versionName=1.2.3` and `versionCode=1002003` from the tag;
- runs the unit tests;
- builds and signs the universal APK with the repository secrets;
- publishes `CrummyStock-1.2.3.apk` and its `.sha256` on the GitHub Release.

### Release notes become the changelog popup

The app shows the GitHub release body once after an update as its **What's new** popup. The
workflow starts from `--generate-notes`, but that is a developer-facing list; edit the published
release so it reads well in the app:

```markdown
## Features
- Products can now be filtered by supplier.

## Fixes
- A sale with a zero-priced item no longer rounds the total down.
```

The dialog strips Markdown heading markers, bold, links and code ticks, keeps bullets, and drops
GitHub's "Full Changelog" line. Short, user-facing bullets are what a shopkeeper will actually
see; internal refactors and version bumps usually do not belong there.

The version code formula is `major × 1,000,000 + minor × 1,000 + patch`, so
`1.2.3` becomes `1002003`. It must increase on every release; Android refuses to
install a lower code over an existing install. Each component has three digits,
so `1.0.100` (`1000100`) stays below `1.1.0` (`1001000`). Tags must be exactly
`vMAJOR.MINOR.PATCH` — the workflow rejects anything else rather than guessing.
Use the same version code for a Play bundle built from the same tag: a Play
upload with a lower code will not install over a GitHub build, and vice versa.

Add these repository secrets once (Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | the `.jks` file, base64-encoded |
| `RELEASE_STORE_PASSWORD` | `storePassword` from `keystore.properties` |
| `RELEASE_KEY_ALIAS` | `keyAlias` |
| `RELEASE_KEY_PASSWORD` | `keyPassword` |

PowerShell, for the first one:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\Users\you\.android-keystores\crummystock-release.jks"))
```

Paste the output into the secret; never commit the keystore or its password.

If you would rather keep the signing key off GitHub entirely, build locally with
the same command and upload the result yourself:

```bash
./gradlew :app:assembleRelease -PversionName=1.2.3 -PversionCode=1002003
cp app/build/outputs/apk/release/app-release.apk releases/CrummyStock-1.2.3.apk
gh release create v1.2.3 releases/CrummyStock-1.2.3.apk --title "Crummy Stock 1.2.3" --generate-notes
```

The in-app updater does not care who uploaded the APK; it only checks the asset
name, the digest GitHub reports, and the signing certificate. A tag push also
starts the workflow above, so if you are publishing by hand because the secrets
are not configured, cancel that run rather than leaving a failed one behind.

**Every release must be signed with the same key as the previous one.** Android
refuses to install an update signed with a different key, and the in-app updater
checks the signature before it offers the installer. If the key is lost, existing
installs cannot be updated in place: they have to be uninstalled and reinstalled,
losing local data unless a backup was exported first.

The in-app updater needs `REQUEST_INSTALL_PACKAGES`. Google Play treats that as a
sensitive permission, so if a Play build is added later it should either use
Play's own in-app update API or keep this permission out of the Play flavour.

## Tests

The test suite is the specification for most of the app's behaviour; please add
to it alongside a change rather than after.

```bash
./gradlew app:testDebugUnitTest
```

Unit tests run on Robolectric, so they execute on the JVM without a device.

## Continuous integration

Every push to `main` and every pull request runs [`.github/workflows/ci.yml`](.github/workflows/ci.yml).
Three jobs run in parallel on Ubuntu with JDK 25:

| Job | Command | Blocks merge? |
|---|---|---|
| Unit tests | `./gradlew :app:testDebugUnitTest` | Yes |
| Assemble | `./gradlew :app:assembleDebug` | Yes |
| Lint | `./gradlew :app:lintDebug` | No, currently advisory |

Lint is deliberately non-blocking while the pre-existing warnings are worked
through — it uploads a report so new warnings are visible, without failing a
pull request on debt that was already there. That should be flipped to blocking
once the baseline is clean.

Failing runs upload the HTML test report and the raw XML results as artifacts,
so you can see which assertions broke without reproducing locally.

If CI fails and it is not obvious why, reproduce with the same JDK version —
most "works on my machine" failures here are a stale JDK or daemon.

## Style

- Kotlin, official code style (`kotlin.code.style=official`, enforced by
  `.editorconfig`-adjacent IDE settings in `.idea/codeStyles`).
- Comments in this codebase explain **why**, not what. If a decision looks
  arbitrary, it usually has a reason recorded next to it — match that.
- Prefer the platform and existing dependencies over adding a new one. Every
  library has to justify its weight in the APK.

## Pull requests

- Keep a change focused; a bug fix should not carry unrelated refactors.
- Describe the user-visible effect, and say what you tested on.
- If you touched theming, run `HighlightColourSchemeTest` and
  `ThemeColorTest` — the colour scheme has a lot of subtle invariants.

## Security

Please do not open a public issue for a security problem. Contact the
maintainer directly instead.
