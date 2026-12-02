# Kiroween 2026 — submission copy (draft)

## Project name
ULTIMATE CONNECT

## Elevator pitch (one line, ≤200 chars)
Phone and computer, stitched into one body from a web page: clipboard, files, camera and links across devices — no app, no account, no server.

## Category
Frankenstein — *Stitch together a chimera of technologies into one app.*

## Inspiration
Our own app, OneZion Connect (PhoneClip), already bridges an Android phone and a Mac:
photos land in the clipboard, files go both ways. But it needs an Android app and a macOS
app, so it only works inside one ecosystem, and only if both apps are installed. The web
already has every part we need — WebRTC, the Clipboard API, the File API, cameras,
vibration — but they were never stitched together. Ultimate Connect is that creature: a
Frankenstein body assembled from browser APIs, where the phone is a hand, an eye and a
voice for the computer, and the computer is the brain.

## What it does
- **Pair without a server.** The computer shows a pairing code (QR when available); the
  phone answers with its own. Both sides exchange SDP by hand and open a WebRTC data
  channel. No signaling server, no account, no install, no third-party network request.
- **Hand.** Send clipboard text and files both ways with a visible receipt and progress;
  a blocked clipboard degrades to a one-click copy button.
- **Eye.** The phone camera becomes the computer's camera (frames over the data channel),
  with a snapshot button.
- **Voice / Link / Ping.** Speak a line on the other device, open a URL there, or vibrate
  and flash it to find it.
- **The lab.** A Frankenstein operating theatre where every capability is an organ grafted
  onto a creature. It breathes when connected, reacts when reflexes fire, and comes alive
  when the link is established.
- **Reflexes.** A small trigger→action engine (loud sound → roar, tilt → arm, darkness →
  glowing eyes, shake → laugh) makes the two devices feel like one body.
- **Demo Limb.** A simulated limb inside the Brain tab, so a judge with one tab can see
  every organ work without granting a permission.

## How we built it
Vanilla HTML/CSS/JS, no framework, no bundler, no build step, no external assets. The
transport is a WebRTC data channel with a manual offer/answer handshake (host ICE
candidates only, same LAN); same-browser tabs use BroadcastChannel for an instant demo.
The creature is SVG + CSS, the sound is Web Audio synthesis, persistence is localStorage.
The reflex engine and protocol validation are pure functions with node tests.

Built with Kiro: the `.kiro/` directory at the repo root holds the spec (requirements,
design, tasks), three steering documents (product tone, lab visual language, wire
protocol), and a dev-checks hook. The app was built in Kiro CLI v3 sessions, slice by
slice, with the spec as the contract.

## Challenges
Serverless pairing is the hard part: WebRTC wants a signaling server, and the whole point
is to have none. We compress the offer/answer into a copyable code (QR when the browser can
render it) and keep ICE to host candidates so the same LAN is enough. Clipboard writes need
a user gesture, so the UI treats copying as a first-class action instead of pretending it
is automatic. File transfer needs chunking and backpressure so a 20 MB photo does not freeze
the tab.

## What we learned
The pairing *is* the product. People will forgive a clunky first pairing if the second use
is instant; they will not forgive an install. And a visible body — a creature that breathes
when the link is up — makes an invisible data channel legible.

## What's next
Audio streaming (phone as a wireless microphone), multi-device mesh (one brain, many
limbs), PWA install, and a QR-only handshake for phones without a keyboard.

## Built with
javascript, webrtc, broadcastchannel, web-audio-api, canvas, svg, clipboard-api, file-api, kiro

## Disclosure
Inspired by our pre-existing app OneZion Connect / PhoneClip (Android + macOS). No code
from it is reused; only the product idea and the protocol lessons. All Ultimate Connect
code was written during the Kiroween 2026 submission period.
