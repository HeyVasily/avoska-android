# Google Play listing, landing page and README pictures

Images for the Avoska store listing in Google Play and for the landing page in `site/`. Everything here is generated from
the app's own sources, so it can be retaken after a UI change.

| File | What it is | Play's requirement it meets |
|---|---|---|
| `icon-512.png` | Hi-res icon: the adaptive launcher icon at full bleed on its background `#ECE7FF` | 512 × 512, 32-bit PNG with alpha, up to 1 MB; Play rounds the corners itself |
| `feature-graphic.png` | Feature graphic: icon, name, the tagline "Files from your computers, always at hand" and the On device tab with mixed files | 1024 × 500, PNG without alpha, up to 15 MB |
| `screenshots/<scene>-light.png` | Phone screenshots, light theme, plain | 2 to 8 per set, 24-bit PNG without alpha, 1080 × 1920 (9:16), each side 320 to 3840 px |
| `screenshots/<scene>-dark.png` | The same scenes in the dark theme, plain | As above |
| `screenshots/framed/NN-<scene>-<theme>.png` | The same scenes with a caption above each, in listing order `NN` | As above |
| `readme/NN-<scene>-<theme>.webp` | Four of the framed screenshots for the repository's README | Not for Play: 540 × 960, about 30 KB each |
| `../../site/img/<scene>-<theme>.png` | The landing page's screenshots: `store-setup`, `store-files`, `store-files-syncing`, `store-files-on-device`, `store-status` | Not for Play: 720 × 1280 with an 8-bit palette; the page draws the frame |
| `../../site/img/og.png` | The picture of a link to the landing page: the feature graphic's layout | Not for Play: 1200 × 630 |

Upload one screenshot set: the framed light set (`framed/*-light.png`, in order 01 to 08) is
the suggested one; the plain or dark sets are alternatives. The listing order and captions are
`SHOTS` in `render.py`:

| # | Scene | Caption |
|---|---|---|
| 1 | `store-files` | Tickets, books, apps and films, all at hand |
| 2 | `store-files-on-device` | Everything you keep works offline |
| 3 | `store-files-menu` | Open any file in the app you choose |
| 4 | `store-share` | Send files from the phone to your computers |
| 5 | `changes-network` | Sync on the networks you choose |
| 6 | `store-files-syncing` | New files arrive by themselves |
| 7 | `store-files-search` | Find any file in every folder |
| 8 | `add-device` | Pair a computer with its QR code |

The screens are debug scenes ([screenshots README](../design/screenshots/README.md)) on in-memory
demo data, with the status bar in SystemUI demo mode: clock 12:00, full battery and Wi-Fi. The
`store-*` scenes exist for these pictures: they show the shared folder "My files" from
`app/src/debug/java/app/avoska/StoreDemoData.kt`, with tickets, books, apps, Linux images,
films, talks and podcasts, some on the phone and one downloading. `changes-network` and
`add-device` are the design scenes. Store scenes stay out of `dev/screenshots.sh`'s default run,
so the design screenshots keep their own data.

## Regenerate

From the repository root. The plain screenshots need the app build (JDK, Android SDK, Go and
NDK r30 in `ANDROID_NDK_HOME`, see [ci.md](../ci.md)), `android-broker` and ImageMagick:

```sh
bash docs/store/capture.sh
```

It builds the debug APK, opens each scene of `capture.sh` in both themes on an API 36 phone
emulator (1080 × 1920, 420 dpi) through the capture step of `dev/screenshots.sh`, and saves
them full size in `screenshots/` and, for the landing page, at 720 × 1280 in `site/img/`. All
pictures come from one run, so the demo data and the status bar match.

The icon, the framed screenshots and the feature graphic need Python 3 with Pillow and
Chromium's headless shell (Playwright's `chromium_headless_shell`, or `CHROME=/path/to/it`):

```sh
python3 -m venv .build/store-venv
.build/store-venv/bin/pip install pillow
.build/store-venv/bin/python docs/store/render.py   # icon, framed, readme, feature, og, check
```

- `icon` converts `app/src/main/res/drawable/ic_launcher_foreground.xml` from VectorDrawable to
  SVG, puts it on `ic_launcher_background`, the layers that `mipmap-anydpi/ic_launcher.xml`
  names, and renders it at 512 × 512. The result is the same pixels as
  `docs/design/logo/avoska-store-512.png` from the logo generator.
- `framed`, `feature` and `og` lay out HTML in the app's colours (`ui/theme/Theme.kt` and the icon
  background) with Roboto, downloaded once into `.build/store/` and checked by its SHA-256, and
  render it with Chromium.
- `readme` scales four framed screenshots down for the repository's README.
- `check` lists every Play image with its format, size and mode and fails on one that breaks the
  rules in the table above.

Run single steps by name, for example `render.py framed check`.
