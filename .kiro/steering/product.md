# Product steering — ULTIMATE CONNECT

Read this before changing what the product *is*. It is short on purpose.

## What this is

A serverless web page that grafts a phone to a computer as one body.
The computer tab is the **Brain**; the phone or tablet tab is a **Limb**.

Two things ride the link:

1. **PhoneClip** — clipboard text and files, both directions, with receipts.
   This is the actual utility. Someone standing at a desktop wants the link they
   copied on their phone to be on the desktop, and the file they photographed to
   be on the desktop, without emailing it to themselves.
2. **The creature** — the lab shell that makes the bridge legible: organs graft
   onto a body, telemetry drives reflexes, and the body reacts as one organism.

The creature is the interface, not the product. When the two conflict, the bridge
wins: a feature that looks good on the creature but breaks a file transfer is a
regression.

## Who it is for

One person, two devices, one room. No accounts, no cloud, no pairing service.
The intended moment is "I am sitting here and my phone is right there."

## Hard product constraints

- **No server, ever.** Static files only. No backend, no signalling service, no
  analytics, no third-party request at runtime. If a feature needs a server, it is
  out of scope for V1.
- **No accounts.** Identity is a four-letter room code that lives in the URL hash.
- **Degrade visibly.** Every capability has a fallback, and a denied permission is
  reported in the UI and the log. A control that silently does nothing is a bug.
- **Receipts are honest.** A transfer is only "complete" when the receiving side
  confirms it, and a size mismatch is reported as a failure, never rounded up to
  success.
- **The demo must prove the protocol.** The Demo Limb speaks the real message bus
  over a loopback transport. A demo that bypasses the transport proves nothing.

## Non-goals for V1

- QR pairing (copy-paste codes only; a QR encoder is not where the effort belongs)
- Multi-user sessions, chat, presence beyond the limb list
- TURN/relay. Same-LAN is the stated envelope for WebRTC pairing.
- Persisting transferred files. Receipts persist for the session; bytes do not.

## Language and tone

English UI. Dry laboratory copy. No emoji, no exclamation marks outside the one
deliberate "IT'S ALIVE", no marketing superlatives. Name things by what they do
(`HAND`, `LINK`, `LAB LOG`) rather than by metaphor.
