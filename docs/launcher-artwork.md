# Launcher artwork — provenance and derivation

**Zion Trackpad** (`ai.onezion.trackpad`) had no `res/` directory and no `android:icon`
in its manifest, so it shipped the Android default robot — next to its sibling app in the
same repo, which made the two look unrelated on the home screen. This is the record of
the icon that replaces it.

The family rules (silhouette language, allowed palette, safe-zone geometry, derivation
algorithm) are defined once, in the OneZion Connect repository:
`docs/launcher-artwork.md`. This file records only what is specific to this app.

## 1. Source, including the one prompt iteration

| | |
|---|---|
| Model | `codex/gpt-6.2-sol` via `POST http://127.0.0.1:3425/v1/images/generations` |
| Requested | `{"model":"codex/gpt-6.2-sol","prompt":"…","n":1,"size":"1024x1024"}` |
| Answer | `HTTP 200`, 21.9 s, 1,236,058 bytes, **1254 × 1254** RGB (colour type 2, no alpha) |
| Requested at (UTC) | 2026-12-07T11:42:45Z (attempt 2, the one used) |
| Raw response SHA-256 | `80a638ff6c85415bc7086b44ce3052a874dfb6d1ac76326ff2ad36290571006d` |
| Committed master `docs/launcher-artwork/source-1024.png` | `03664486b9fb031f1c27c0716209a72f9bbdab162538fbef31ea11a807a65aaf` |
| Prompt (verbatim) | `docs/launcher-artwork/generation.json` |

**Attempt 1 failed the 48 px acceptance test and was replaced.** Its prompt put the
sheep's hoof on the trackpad plate, so head and plate touched and merged into one cream
mass: at 48 px the mark read as a lump on a bar, not as a device. Attempt 2 changed
three things — only head and horns (no body, no hooves), a forced horizontal gap of empty
navy between the head and the plate so they are two separate shapes, and a shorter,
wider plate. Attempt 1 is recorded here rather than discarded:
raw SHA-256 `25b58fe445d6a0c1…` (full value in the OneZion Connect report,
`docs/reports/2026-12-07-icon-generation.md`), model and endpoint identical, and its
rendered set was never committed.

Accent line of the accepted prompt:

> below the sheep, a wide low rounded-rectangle trackpad plate in cream #FBEFDF with a
> dusty blue #516E82 round pointer dot in its centre. Only the sheep's head and horns
> are visible, no body and no hooves. The head sits well above the plate with a clear
> horizontal gap of empty flat navy #16374B between the bottom of the head and the top
> edge of the plate, so the head and the plate are two separate shapes that do not
> touch. The head leans forward toward the plate.

## 2. Palette

Ground `#16374B`, cream `#FBEFDF`, horn blue `#516E82`, ink `#583F25` — the master's
palette, unchanged, with cream carrying the glyph as the inventory specified. Measured
back out of the committed source (8-bit quantised histogram): `#103048` 64.2 %,
`#F8E8D8` 18.2 %, `#083048` 8.7 %, `#486880` 6.3 %.

The device reads as a device, not as a second mascot, because the plate is the only
horizontal band in the family and the pointer dot is the only isolated dot.

## 3. Derivation

Same algorithm and the same script as the rest of the family
(`docs/launcher-artwork/render_icons.py` in the OneZion Connect repo). Numbers for this
app, all in `docs/launcher-artwork/checks.json`:

| Step | Result |
|---|---|
| Corner-seeded flood fill, tolerance 24, sampled ground `#10364C` | 72.3 % of the canvas removed |
| Feather: 1 px erode + radius 1.0 blur, edge unmixed against the ground | no navy halo on the transparent layer |
| Safe-zone fit: bbox ≤ 66.7 % and inside the 72/108 dp circle | bbox 52.3 %, max opaque radius 333.9 px of 341.3 px, centre offset (0, 0) px |
| Corners transparent | alpha `[0, 0, 0, 0]` |
| Subject opaque | 99.22 % of the core at alpha 255 |
| Monochrome | one colour, `#FFFFFF` + alpha; 11,467 enclosed ink pixels punched out |

## 4. What is in the tree

| Path | What it is |
|---|---|
| `native/android/trackpad/res/mipmap-{m,h,x,xx,xxx}dpi/ic_launcher.png` | legacy square, 48/72/96/144/192 |
| `…/ic_launcher_round.png` | legacy circular clip, same sizes |
| `…/ic_launcher_foreground.png` | adaptive foreground, 108/162/216/324/432, transparent |
| `…/ic_launcher_monochrome.png` | adaptive monochrome, same sizes, `#FFFFFF` + alpha |
| `…/mipmap-anydpi-v26/ic_launcher{,_round}.xml` | the three layers wired together |
| `…/values/colors.xml` → `ic_launcher_background` | `#16374B` |
| `native/android/trackpad/AndroidManifest.xml` | gained `android:icon` and `android:roundIcon` |
| `native/android/trackpad/build.sh` | now runs `aapt2 compile --dir res` and links the result with `-R`; before this, `res/` did not exist and aapt2 was invoked with no resources at all |
| `docs/launcher-artwork/` | source, masters, store icon, `generation.json`, `checks.json`, `assets.json` |

The `build.sh` change is required, not cosmetic: this app is built without Gradle, and the
old link line passed no resources, so an icon added to `res/` alone would never have
reached the APK.

## 5. Verification

`.github/workflows/trackpad.yml` (new) runs `native/android/trackpad/build.sh` on a GitHub
runner — the same `aapt2 compile` + `aapt2 link` + `apksigner` + `aapt2 dump badging`
sequence the owner runs locally — so a green run proves the icon is compiled, linked into
the manifest and present in a signed APK. Nothing is built on A1.

## 6. Licence

Original artwork generated for this app; no third-party mascot, no traced logo, no stock
icon set, nothing GPL. No attribution obligation.
