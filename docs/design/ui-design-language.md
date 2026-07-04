# Entercom UI Design Language — "Field Radio" (ENT-UI-002 REV B)

Date: 2026-07-04 · Status: **approved**
Living prototype: `docs/design/ui-prototype.html` (open in browser — PTT, presets, rockers are interactive)

## Concept

Military field radio / FRS walkie-talkie heritage: equipment that looks operable with gloves in the rain. Chosen over "instrument panel" (bike-computer dark) and "daylight paper" (Swiss print) directions.

## Palette

| Token | Hex | Role |
|---|---|---|
| olive | `#39422F` | screen surface |
| olive-dk | `#272E21` | chassis / inset panels |
| olive-lt | `#4C5740` | idle keys |
| tan | `#CF9B3A` | primary action (everyday verb) |
| signal orange | `#BF4F24` | **urgent only** — hazard key, TX state, lost rider. Appears nowhere else |
| lcd amber | `#E2A83D` on `#181510` | traffic LCD text |
| paper | `#E6DFC8` | docs, QR plate |
| signal-age trio | `#7BB069` / `#CF9B3A` / `#BF4F24` | fresh / stale / lost |

No gradients (except LCD glass shadow). No rounded corners anywhere.

## Type

- **Chakra Petch 500/600/700** — operator voice: headlines, keys, body. Tracking +2…+5 on caps.
- **Fragment Mono 400** — machine voice: LCD traffic, data readouts, annotations, doc chrome.
- Rule: reader tells who's talking from letterforms alone. Stencil fonts rejected (cliché).

## Form language

- **Chamfered plates, not rounded cards**: `clip-path` corner cuts 5–18 px, like cut metal tags. Zero `border-radius` in the product.
- **Physical press**: every control travels 3–4 px down on press (`border-bottom` collapses + translateY). Depth = pressability, never decoration.
- **Signal age = segment bars** (4 draining segments per rider), not glowing dots. 4 segs = heard <10 s, 2 = quiet 10–60 s, 1 = off-mesh >60 s.
- **Traffic LCD**: amber-on-black inset panel, scanline overlay, last 4 events only, machine-voice mono. Not a chat feed — a radio readout.
- **Rocker switches** (ON/OFF two-state) instead of iOS toggles.
- **TX state**: PTT plate switches to crawling diagonal hazard chevrons + "ON AIR", LCD clock counts to 10.0 s cap.
- Confirmation via LCD line, not floating toasts.

## Screen anatomy (Ride — primary surface)

Top→bottom by decreasing glance-frequency, increasing thumb-reach:
1. **A — Roster**: rider plates + signal-age segments
2. **B — Traffic LCD**: last 4 events, no scroll
3. **C — Preset keys**: 3×2 grid (STOPPING / HAZARD / REGROUP / PUNCTURE / LEFT / RIGHT)
4. **D — PTT plate**: ≥96 pt tall, bottom edge

## Sound design (earcons)

Voice-first input (wake word "entercom" + button-gated voice + on-screen) means audio feedback is part of the design language, not an accessory. Every action acknowledged by sound:

| Earcon | Character | Trigger |
|---|---|---|
| `listen-open` | two-tone rising chirp | wake word ack + PTT open — deliberately the same sound |
| `sent` | short high blip | message confirmed to mesh |
| `roger` | squelch-tail beep | own clip finalized; appended after played clips |
| `error` | low double buzz | no match / no mesh |
| `rider-join` / `rider-lost` | subtle ticks | roster change |

Character rule: earcons sound like the UI looks — square-wave, radio-squelch DNA, < 400 ms. Sourcing: in-house synthesis preferred; CC0/CC-BY acceptable with credits in Settings → About → Sound credits.

## Operating procedures (the six rules)

1. **Glove-first** — 64 pt min targets, 3–4 px press travel, hittable blind through a mitt.
2. **Glance, not read** — fixed zones, status = color at known position, 300 ms budget.
3. **One urgent ink** — signal orange means act-now, nowhere else.
4. **Sound is the real UI** — TTS + clips primary; screen confirms, doesn't converse.
5. **No scroll on Ride** — ever. Old traffic dies visually.
6. **Honest hardware** — if it casts a shadow it moves; if it moves it transmits.
