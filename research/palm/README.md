# Palm rejection research

Goal: measure, then improve, how Penable tells a resting hand from a deliberate finger.
Plan and results are kept here so nothing lives only in a chat.

- `data/` raw recordings, **git-ignored** (the repo is public; other people's hand data
  needs their consent first). Back up by copying the folder; it is plain text.
- `PROTOCOL.md` the scripted steps. Each step is its own recording, so steps label themselves.
- `tools/palm-record.sh <step>` records raw kernel input (touch with contact size, pen with
  tilt and hover, volume keys as live labels) over adb. Nothing is read from any app.
- Record with the bench app (`app.penable.bench`) in front, never real notes. Each step also saves `<name>.decisions`: what the app decided for each touch (bench build only, `Trace.kt`).

## Findings so far
- OPPO Pad Mini (OPD2515): pen and finger are separate input devices (`touchpanel_pen`,
  `touchpanel`), same coordinate space (26880 x 40320).
- Finger reports contact size (TOUCH_MAJOR/MINOR, 0-255) but no pressure. Pen reports
  pressure (14 bit) and tilt X/Y (+-60). Pen hover (ABS_DISTANCE) is only 0 or 1.
