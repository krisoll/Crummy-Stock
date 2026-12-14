**Support me on Ko-fi:** [![Ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/krisoll)

**Follow me on Socials:** [![Instagram](https://img.shields.io/badge/Instagram-E4405F?style=for-the-badge&logo=instagram&logoColor=white)](https://www.instagram.com/krisoll/) [![Twitter](https://img.shields.io/badge/Twitter-000000?style=for-the-badge&logo=x&logoColor=white)](https://x.com/krisoll) 

**Try it on desktop with the companion:** [krisoll.github.io/Crummy-Stock-Web](https://krisoll.github.io/Crummy-Stock-Web/) 

**Join the community:** [![Discord](https://img.shields.io/badge/Discord-5865F2?style=for-the-badge&logo=discord&logoColor=white)](https://discord.gg/schG4aJ24T)

# Crummy Stock — Android

[![CI](https://github.com/krisoll/Crummy-Stock/actions/workflows/ci.yml/badge.svg)](https://github.com/krisoll/Crummy-Stock/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/krisoll/Crummy-Stock)](https://github.com/krisoll/Crummy-Stock/releases/latest)
[![Licence: AGPL v3](https://img.shields.io/badge/licence-AGPL--3.0-blue)](LICENSE)

An offline-first stock and sales tracker for a small shop, built with Jetpack Compose.

Everything lives on the device by default. There is no account, no CrummyStock backend, no analytics and no crash reporting. Optional multi-device sync can write stock and sales to a private repository or shared folder you control; otherwise the app uses the network only for a Wi-Fi backup transfer and the update check, which you can turn off.

It is the mobile companion to the **Crummy Stock Desktop** app, and the two can exchange backups over Wi-Fi.

<p align="center">
  <img src="docs/screenshots/inventory.png" alt="Crummy Stock inventory screen" width="300">
</p>

## Features

- **Inventory** — products with barcode or QR codes, photos, categories, tags, stock counts and low/out-of-stock filtering.
- **Sales** — a cart that applies promotions automatically, with receipt rendering, undo, and cancellable sales.
- **Promotions** — category- or product-scoped discounts, either a fixed amount or a percentage, with optional start/end scheduling.
- **Supplies** — materials, providers and purchase entries with cost tracking.
- **Costing** — add the materials a product is made from and see its cost and margin at the latest purchase prices.
- **Multi-device sync** — keep a main inventory and its branches on the same stock through a private GitHub repository or a shared folder, with per-location stock, sales, and branch catalogue requests.
- **Reports** — daily and ranged reports, charts, and CSV/JSON export.
- **Backup** — a full export/import archive, plus device-to-device transfer over the local network.
- **Updates** — checks the project's GitHub releases at most once a day, verifies the APK's checksum and signing certificate, installs it through Android's package installer, and shows a one-time "What's new" popup afterwards.
- **Customisation** — the whole app can be repainted and re-typeset to match your shop. See [Customisation](#customisation).
- **English and Spanish** — per-app language selection, independent of the system locale.
- **No telemetry** — nothing about you or your shop ever leaves the device unless you export or sync it. The only automatic request is the update check, which sends no shop data and can be turned off.

## Screenshots

| Inventory | Sales |
|---|---|
| ![Inventory](docs/screenshots/inventory.png) | ![Sales](docs/screenshots/sales.png) |

| Promotions | Settings |
|---|---|
| ![Promotions](docs/screenshots/promos.png) | ![Settings](docs/screenshots/settings.png) |

## Customisation

Almost nothing about the look of the app is fixed. **Settings → Personalise**
rebuilds the palette, the type and the motion from choices you make, and every
screen follows — there is no "theme" that only some parts of the UI respect.

### Colours

Five independent channels, each switchable on its own:

| Channel | What it drives |
|---|---|
| **Background** | The page behind everything |
| **Panel** | The cards and sections resting on the page |
| **Button** | Filled buttons, the FAB, and anything else that demands action |
| **Highlight** | Selected filters, the active-tab indicator, emphasised headings |
| **Text** | Every label, value and heading in the app |

Because the five are derived from one another rather than hard-coded, any
combination stays legible: pick a dark background and the app derives a light
ink automatically, so you never end up with black text on a black page. Each
channel has a live preview before you commit, and the whole palette can be
saved as a named theme, exported in a backup, and reapplied later — or sent to
the desktop app over Wi-Fi.

There are five built-in palettes to start from — **Default**, **Sage**,
**Sunset**, **Ocean** and **Midnight** — plus a full HSV picker for anything else.

### Type

Eight bundled typefaces — **Darumadrop One**, **Charis SIL**, **Coiny**,
**Enriqueta**, **HennyPenny**, **Lacquer** and **Limelight** — plus the system
font, sans-serif, serif, monospace and cursive families. Text size is a
separate scale, so a shopkeeper who wants large type does not have to accept a
comic font to get it.

### Motion, sound and animation

- **Motion speed** — one setting (off, fast, normal, slow) that scales every
  animation in the app, so the transitions can be calmed down or switched off
  as a whole.
- **Scanning feedback** — an audible beep and a haptic buzz, each toggled
  separately, and the beep tone itself can be replaced with your own file. Both
  are silent no-ops on hardware that cannot do them.
- **Startup screen** — show it or not, pick the image it draws, its size, and one
  of four disc styles behind it (none, soft, solid, outline).
- **Sale animation** — the celebratory flourish shown after a sale can be
  replaced with your own `.lottie` file.

### Language

The app ships in English and Spanish, and the choice is per-app rather than
system-wide, so it does not change how the rest of the phone behaves.

## Building

Requires Android Studio with support for AGP 9 and JDK 25. `compileSdk` is 37, `minSdk` is 24.

```bash
./gradlew app:assembleDebug
./gradlew app:testDebugUnitTest
```

Release builds are **unsigned** unless you supply your own key. Copy
[`keystore.properties.example`](keystore.properties.example) to `keystore.properties`
and fill it in — that file is git-ignored. See [`CONTRIBUTING.md`](CONTRIBUTING.md).

```bash
./gradlew app:assembleRelease   # universal APK
./gradlew app:bundleRelease     # .aab for Play
```

> **Data is local to this device by default.** Uninstalling the app, or clearing its storage,
> removes the shop's records from the phone. If sync is enabled, the hub keeps its own copy;
> delete that separately. Export a backup regularly.

## Updates

The APK is distributed through [GitHub Releases](https://github.com/krisoll/Crummy-Stock/releases).
**Config → App updates** can check immediately, and by default the app also checks once a day
when it opens. The check asks GitHub's public API for the latest release and sends no shop data;
a download starts only when you tap Update.

The updater can only update builds that already contain it. The first release that ships this
feature has to be installed once by hand (or through a tool such as Obtainium); after that, later
releases are offered in-app.

Every download is verified before Android sees it: the app compares it with the SHA-256 digest
GitHub reports for the asset and checks that the APK is signed with the same key as the installed
app. A file that fails either check is discarded. Android then asks for the usual "install
unknown apps" permission the first time. This also means a debug build (signed with the debug
key) will correctly refuse a release APK; test the updater with a signed release build.

On the first launch of a new version, a **What's new** popup shows that release's notes once.
When the update came through the app, the notes are saved before the installer opens and work
offline; a hand-installed update fetches them from GitHub, with a generic fallback if the device
is offline. The popup uses the GitHub release body, so maintainers should write the user-facing
features and fixes there (Markdown headings and bullets are displayed as readable text).

Automatic updates depend on releases being signed with the same key and carrying a higher
`versionCode` than the previous one. The release workflow does both from the tag; see
[`CONTRIBUTING.md`](CONTRIBUTING.md#publishing-a-release).

## Multi-device sync

**Config → Sync between devices** turns a phone into either the main inventory or a branch. The
hub is a private GitHub repository (a fine-grained token with Contents read and write) or a shared
folder you pick. Nothing is uploaded until you press **Sync now**; the optional launch prompt never
syncs on its own. An empty GitHub repository is fine: the first sync creates the hub and that
device becomes the main inventory.

The main inventory owns products, prices, categories, promos and photos. A branch owns its stock
and sales; its catalogue edits reach main as requests to apply. Product photos travel by content
hash, so the same picture is stored once and never uploaded twice. The GitHub access token is kept
in a separate private preference file, excluded from Android backup and from CrummyStock backups.

The first device to sync an empty hub automatically becomes the main inventory and pushes
its full local state as the initial commit. A device joining an existing hub is treated as a
branch even if its saved role still says Main; the hub's main location is authoritative. For a
clean setup, sync your intended Main device first. If a sync reports “The hub changed while
pushing”, it is retrying because another device committed first: wait for that sync to finish
and press **Sync now** again. A persistent failure usually means the hub branch is protected or
requires pull requests/signed commits — use an unprotected private repository and branch for the
hub.

## Architecture

The app is a single-module Compose application with a deliberately small dependency set:

```
app/src/main/java/com/example/stockapplication/
├── data/            domain models, Room database, repository, import/export
│   ├── sync/        device sync engine, GitHub and folder transports
│   ├── transfer/    local-network backup server and uploader
│   └── update/      GitHub release check, APK download and verification
└── ui/
    ├── components/  shared composables (dialogs, pickers, charts, scanner)
    ├── screens/     one package per feature area
    ├── theme/       colour-scheme resolution and typography
    └── viewmodel/   screen state holders
```

Two things worth knowing before changing anything:

- **Theming is computed, not hard-coded.** `resolveColorScheme` layers the user's five colour channels onto a base palette, and `highlightedScheme` derives the Material slots from them. Text colour deliberately wins over every accent so labels never follow a button colour. If you add a composable that reads `colorScheme.error` for something other than an inline warning, check it against a dark panel — `error` is the one slot the theme never derives.
- **Promotions are evaluated in `PromoEngine`**, which is pure and heavily tested. Discounts are stored as basis points and cents, never floats.

## Tech stack

- [Jetpack Compose](https://developer.android.com/jetpack/compose) with Material 3, including the adaptive navigation suite
- [Room](https://developer.android.com/training/data-storage/room) for local persistence, via KSP
- [CameraX](https://developer.android.com/media/camera/camerax) and [ML Kit](https://developers.google.com/ml-kit) for barcode and QR scanning
- [Coil](https://coil-kt.github.io/coil/) for images, including animated GIF and WebP
- [Lottie](https://airbnb.io/lottie/) for the sale animation
- [ZXing](https://github.com/zxing/zxing) for QR code generation on printable labels
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) for settings
- Robolectric and JUnit for the ~60-class unit test suite

## Project structure

| Path | Purpose |
|---|---|
| `app/src/main/java/` | Application source |
| `app/src/test/java/` | JVM unit tests (Robolectric) |
| `app/src/main/assets/crummy_stock/` | Sale animation artwork |
| `app/src/main/assets/font-licences/` | SIL OFL texts for the bundled typefaces |
| `docs/screenshots/` | README screenshots |
| `docs/SYNC.md` | Multi-device sync setup and data model |
| `docs/supplies-materials-plan.md` | Design notes for the supplies feature |
| `scripts/fetch-font-licences.ps1` | One-off licence fetch helper |

## Credits

- Bundled fonts are from [Google Fonts](https://fonts.google.com/), under the SIL Open Font License 1.1 — see [`NOTICE`](NOTICE) and `app/src/main/assets/font-licences/`.
- Sale animation artwork by Krisoll.
- Third-party libraries remain under their respective licences.

Crummy Stock Android is designed as a companion to the Crummy Stock Desktop app.

## Privacy

Crummy Stock Android is local-first: there are no accounts, no CrummyStock backend, no analytics, and no crash reporting. Read the [Privacy Policy](https://krisoll.github.io/Crummy-Stock/privacy.html) for details on what the app stores, the permissions it uses, how backups and optional sync are handled, and your rights.

## License

Crummy Stock Android is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [LICENSE](LICENSE) for the full text.

Copyright (C) 2026 Krisoll. Third-party components remain under their respective licenses; see the Credits section above.
