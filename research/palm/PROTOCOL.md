# Recording protocol (v1)

Open the bench app (`app.penable.bench`) on a blank page, pen tool. One recording per step:
`tools/palm-record.sh <step> 120` (2 minutes) or stop with Ctrl-C. Tablet flat on a desk
unless the step says otherwise. Press **volume down** whenever a touch goes wrong (the page
moved, zoomed or something was selected that you did not mean), **volume up** whenever a
deliberate gesture was ignored.

| Step | What to do | Expected |
|---|---|---|
| s1-write-rest | Write a paragraph normally, palm resting. Never use a finger on purpose. | Every finger touch is a false positive |
| s2-write-anchor | Same, with the little finger anchored on the glass | same |
| s3-write-lift | Write, lifting and replanting the hand often, all over the page, including the edges | same |
| s4-write-fast | Write quickly, small and cramped | same |
| s5-hold-bezel | Hold the tablet in the other hand by the bezel/edge (thumb may touch the glass) and write | same |
| s6-lap | Tablet on knees, tilted, write | same |
| g1-scroll | Pause, then scroll with one finger up and down, ten times, with a pause between | Each scroll should work |
| g2-pinch | Pinch to zoom in and out, ten times | Each should work |
| g3-tap | Double tap to fit page, ten times; single tap a text box, five times | Each should work |
| m1-write-then-scroll | Write a line, lift pen, scroll straight away, repeat ten times | Scroll within about a second |
| m2-pinch-as-pen-arrives | Start a pinch, bring the pen in range part way through, ten times | Pinch kept |
| h1-left | Repeat s1 with the pen in the left hand (and the Writing hand setting on Left) | |

Record who, which hand, which device, and anything unusual in the step name or a `notes`
line appended to the file.
