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
- Mistouches concentrate low on the screen (2026-12-09, user report and data): in s3 83% of
  finger contact starts were in the bottom quarter (y above 1890 of 2520 px) while the pen
  was there only 15% of the time. The stray zoom/pan and the stray tap began at y 2050-2110.
  The hand's heel lands well below the pen tip, near the bottom edge.
- Fault found in s3: a 2-contact touch beginning under the writing hand moved the view
  (zoom and pan) without counting as a pinch or drag, and was never put back (only cancelled
  touches are undone). Candidate fixes are in the notes for the next step, not yet built.
- Holding the tablet by the edge (s5): 7 of 18 finger contacts were within 80 px of a side
  edge (none in any other recording except 2 in s1). Two of them were acted on (a 2-contact
  view move at 47.8 s, undone 1.4 s later by the pen arriving; a tap at 125.4 s). Candidate:
  a touch that starts at the very edge is the holding hand and should be ignored.
- Logging gap: the decision log only records touches that start as ACTION_DOWN. Touches that
  begin while the pen is down, and page moves in general, need their own log lines.

## Field recording (no cable needed)
The bench app (teal icon) logs every touch, pen and hover event, the app's decisions and every
change to the view, to its own files folder. In the editor, **volume down** marks "a touch went
wrong" and **volume up** marks "a deliberate gesture was ignored" (the keys do not change the
volume there). Use it for real practice notes for a few days, then run `tools/palm-pull.sh clear`
with the tablet connected. Pulled logs land in `data/<model>/*-field.decisions`.

## External pen test, 2026-12-09 (logs in `pen-tests/`, git-ignored), checked against the code
- Hand at the bottom edge triggered the system Home gesture (finger contact at y=2476; the
  gesture strip starts at 2471). The navigation bar WAS hidden at that moment (insets null from
  22:09:11 to 22:10:43), so hiding it is not enough on ColorOS. The log shows
  `isGestureMisTouchPreventionEnable = false`. Untested idea: hide the status bar too.
- `mEglSurface == EGL_NO_SURFACE` (about 28,000 times) is not a Penable fault as such:
  Notability logged it 24,338 times in the same day's test.
- Pen feel ("more effort than Notability"): not pressure, sample rate, missing prediction or
  buffered input (Penable uses MotionEventPredictor and requestUnbufferedDispatch). Left to
  test: the Ink brush's smoothing and the pressure-to-width curve.
- The pen driver sends negative tilt as unsigned 16-bit; what apps receive is unverified.
- Tested 2026-12-09 on the bench app with `input swipe` from the bottom edge: with only the
  navigation bar hidden, 3 of 3 swipes went Home (reproduces the report). With the status bar
  hidden too, 3 of 3 still went Home (`isGestureMisTouchPreventionEnable = false` either way).
  Full screen does not help; change not kept.

## Blind pen test (bench app: note menu, "Test pen N of 3: next")
The mapping is `testFamilies` in `Ink.kt`; keep it from the tester until they have chosen.
Injected zigzag (2026-12-09), same input to each: both unsmoothed pens followed it exactly;
the smoothed one cut about two thirds off its height. (Injected timing is not handwriting
timing, so the size of the effect on real writing will differ.) The choice is logged as
`brush N` lines in the decision log.

### Result (2026-12-09)
Blind: pen 1 (no smoothing, pressure width) "really great"; pen 2 (smoothed, the old pen)
"good"; pen 3 (no smoothing, even width) brought back the extra effort. Adopted pen 1.
Smoothing is now a per-pen setting, off by default, saved with each stroke; the test pens
are gone. Strokes saved before this have no mark and so draw unsmoothed.
Later the same day it became a slider, 0.0 to 1.0: each tenth is 4 ms of averaging window at
180 Hz, so the old pen (20 ms) is 0.5. Injected zigzags flatten steadily from 0.0 to 1.0.
