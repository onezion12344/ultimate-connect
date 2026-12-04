# ULTIMATE CONNECT — demo video script (<3:00, English)

Record at 1440p if possible. Real devices, real clicks, no cuts that hide waiting.
All sounds in the video must be original (the app's own synth or silence); no music.

---

## ⚠ Honesty audit of the 48 s draft

The table below records what the draft showed, what it claimed, and where the two
diverged. The pickup plan that follows fixes only the divergences — it does not
re-shoot footage that is already honest.

| Draft segment | What was actually shown | Caption as written | Problem |
|---|---|---|---|
| Pairing | Paste-code WebRTC pairing, both screens | Accurate | Keep as-is |
| Clipboard (computer → phone) | Text sent; "SENT" receipt on brain | Accurate | Keep as-is |
| File receipt | Progress bar; receipt line in log | Accurate | Keep as-is |
| Clipboard (phone → computer) | Not shown | "Clipboard and files go both ways" | **Overstated; needs pickup** |
| Eye thumbnail | Grey/synthetic iris in demo frame | Implicit: real camera | **Ambiguous; needs label fix or pickup** |
| Reflex | No real reflex event triggered | "A reflex engine wires the senses" | **Not demonstrated; needs pickup or label drop** |
| Kiro section | A text card with no readable content | "spec as the contract, steering…" | **Not proved; needs readable shot or narrowed claim** |

---

## Pickup plan — at most three clips

Shoot these only if the full features work reliably. Each clip has a **deadline
fallback** (what to do if it cannot be recorded) so the final edit is never dishonest.

---

### Pickup A — Phone → computer clipboard (required)

**What to record (≈ 10 s)**

1. On the phone limb page: tap the HAND panel, type a short test string into the
   send field — suggested text: `UC-TEST-42` (synthetic, no personal data, clearly
   not pre-filled).
2. Tap SEND. On the laptop, the HAND panel shows the received text and a COPY button.
3. Zoom or crop to show both: the phone field containing `UC-TEST-42` and the laptop
   HAND panel with that string and a green receipt. The lab log line reading
   `clipboard:receipt … mode:auto` or similar must be visible.

**Privacy-safe capture:** Cover the laptop's browser address bar and any other tabs.
The phone URL bar may show the room hash — that is a temporary code and not personal
information, but blur it if preferred.

**Corrected caption:** "Text typed on the phone appears on the laptop."

**Deadline fallback:** If the reverse direction cannot be recorded cleanly, cut the
"go both ways" claim and replace the caption at 1:00–1:25 with: "Clipboard from
computer to phone, with a receipt." The file-transfer footage already in the draft
remains. Do not assert bidirectional text if only one direction is shown.

---

### Pickup B — Kiro: readable steering + real check output (required)

**What to record (≈ 12 s)**

The existing text-card shot proves nothing. Record two sub-shots and cut them together:

**B1 — Steering file (≈ 5 s):** Open `.kiro/steering/protocol.md` in the editor.
Zoom so the heading "Protocol steering — ULTIMATE CONNECT" and two or three bullet
lines (e.g. the `MAX_FILE_BYTES` constant) are legible without being full-screen.
This is public design documentation — no personal information anywhere in this file.

**B2 — dev-check output (≈ 7 s):** In a terminal, run `node tools/dev-check.mjs`.
Scroll to the passing summary. The DEVLOG records the expected output:
```
node --check   12 modules + tools + tests        clean
npm test       107 unit tests                    passing
```
Crop the terminal to exclude any path that contains a username. A macro like
`cd ~/Projects/orca/Kiroween2026/ultimate-connect && node tools/dev-check.mjs`
run from a clean terminal window leaves only the tool output visible.

**Corrected caption (replace the existing Kiro card):** "Kiro steering kept the
protocol numbers in the docs and the code in sync. The save hook runs a syntax check
on every file; 107 unit tests pass."

**Deadline fallback:** If only the steering file can be shown, use: "Kiro steering:
protocol numbers written once, referenced everywhere." Drop the hook and test claims.
If neither is demoable, cut the Kiro section entirely rather than show a text card
that proves nothing.

---

### Pickup C — Camera and/or reflex (conditional — record only if demonstrable)

The Eye and Reflex segments are only worth recording if the behaviour is reliable.
Do not force it if the camera feed is choppy or the reflex rule misfires.

**Camera (≈ 8 s):** With the phone camera streaming to the brain, point the phone at
something with hard edges — a printed page or a ruled notebook. The laptop's Eye panel
must show a recognisably different image from the synthetic iris. Crop the phone's
camera view out of frame; show only the laptop display receiving the feed.

**Corrected caption:** "The phone's camera streams to the laptop." (Remove "becomes
the computer's camera" — that is a product claim, not a description of what is shown.)

**Reflex (≈ 8 s):** Set a mic-level reflex rule (e.g. CLAP → ROAR). With the phone's
mic organ active, clap once. The lab log must show a `reflex:fire` line and the
creature must visibly change state. Record both screens simultaneously, or record the
laptop screen alone and confirm the log line is readable.

**Corrected caption:** "A mic-level reflex rule fires when sound crosses the
threshold. The creature reacts on the laptop."

**Deadline fallback — camera:** Keep the Eye thumbnail but replace "The phone's camera
becomes the computer's camera" with "The Eye organ streams a live feed from the phone.
(Demo feed shown.)" if the synthetic iris is what is visible.

**Deadline fallback — reflex:** If a real reflex cannot be reliably triggered on camera,
cut the reflex segment entirely and trim 15 s off the runtime. Do not describe a reflex
engine over footage that does not show one firing.

---

## Revised shot order

Using the existing draft plus the three pickups, the final edit runs:

| Segment | Source | Time (approx) |
|---|---|---|
| Title / problem statement | Draft 0:00–0:30 | 0:30 |
| Pairing (paste-code WebRTC) | Draft 0:30–1:00 | 0:30 |
| Hand: computer → phone clipboard + file receipt | Draft 1:00–1:25 | 0:25 |
| Hand: phone → computer clipboard | **Pickup A** | 0:10 |
| Eye: camera feed (real or labelled synthetic) | Draft + Pickup C (conditional) | 0:10 |
| Link / Ping | Draft 1:45–2:00 | 0:15 |
| Reflex (conditional) | Pickup C | 0:08 |
| Kiro: steering file + dev-check output | **Pickup B** | 0:12 |
| Closing wide shot | Draft 2:35–2:52 | 0:17 |
| End card | Draft 2:52–3:00 | 0:08 |
| **Total** | | **≈ 2:45** |

If Pickup C is cut, total ≈ 2:27. Either is under 3:00.

---

## Shot checklist (corrected)

- [ ] Pairing code flow visible end to end (both screens readable). *(draft)*
- [ ] Clipboard text typed live on phone, `UC-TEST-42` or similar synthetic string. *(Pickup A)*
- [ ] Receipt line visible in lab log for phone → computer direction. *(Pickup A)*
- [ ] File transfer with progress and receipt. *(draft)*
- [ ] `.kiro/steering/protocol.md` heading legible on screen. *(Pickup B1)*
- [ ] `node tools/dev-check.mjs` output with passing count visible; username path cropped. *(Pickup B2)*
- [ ] Camera frame on laptop is a recognisable real image — OR synthetic iris labelled as such. *(Pickup C or deadline fallback label)*
- [ ] Reflex fires with a lab log `reflex:fire` line readable — OR segment cut. *(Pickup C or cut)*
- [ ] No caption claims a feature not shown in the same cut.
- [ ] Duration < 3:00; English captions burned in.

---

## Evidence gates

1. **Bidirectional clipboard** — both directions must show a receipt line in the lab log; "both ways" caption is blocked until Pickup A is in the edit.
2. **Kiro section** — the steering file heading and the passing test count must be legible on screen; the existing text-card shot does not meet this gate.
3. **Camera** — if the laptop's Eye panel shows the synthetic iris, the caption must say so; a caption implying a real camera feed is blocked unless a real feed is visible.
4. **Reflex** — the segment requires a `reflex:fire` log line in the same cut; if that line is not visible, the segment is cut rather than relabelled.
