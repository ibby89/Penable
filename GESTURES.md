# Pencil, finger and double tap

Check every new gesture against this before adding it.

**The pencil makes marks and uses the chosen tool. A finger never draws: it moves the
page and handles objects.** Objects are shapes, pictures and typed boxes; handwriting
is not one.

| Gesture | Finger | Pencil |
|---|---|---|
| Single tap on an object | Selects it (any tool) | Selects with Text, lasso, shapes or hand; draws with pen or highlighter |
| Double tap on a typed box | Edits its words, cursor where tapped | The same with Text, lasso, shapes or hand; draws with pen or highlighter |
| Double tap on a shape | Selects it | Selects it: on its line with pen or highlighter |
| Double tap on a picture | Selects it | Selects with lasso, shapes or hand; draws with pen or highlighter |
| Double tap on empty page | Fit page width; again to go back | Draws |
| Single tap outside a selected object | Closes it | Closes it, then does what the tool does |
| Drag on a selected object | Moves it; handles resize and turn | The same (the eraser still erases) |
| Drag elsewhere | Scrolls; two fingers zoom | The tool |

An unfilled shape is picked by its outline only, so that taps inside a frame go to what
is in it; a filled shape anywhere on it. A tap on a checklist box ticks it.

Selected objects: corners scale, the round handle turns (it settles at level and
upright), and a typed box's side handles change its width. A turned box is shown level
while it is typed in.

## Pen buttons

A button on the barrel of a pen switches to its tool; pressed again it goes back to the
tool in use before. Only standard Android signals are read, nothing from a maker's own
software: the stylus button keys (`KEYCODE_STYLUS_BUTTON_*`), a button pressed while the
pen hovers (`ACTION_BUTTON_PRESS`), and a mouse wheel from a device that reports itself
as a stylus or whose name has "pen" or "stylus" in it (wheel up is the button nearer the
nib, down the far one; the Xiaomi Focus Pen is thought to work this way, unconfirmed).
The first time a pen touches the screen Penable offers to set it up (known pens get their
usual actions; others are asked to press their buttons, which are then remembered for that
pen). Later pens are offered quietly as a banner in the library. Settings, Pens, sets up or
changes any pen again.
A mouse wheel from anything else still scrolls the page. The OPPO Pencil's swipe is
separate (it is named "Pencil") and keeps its own setting. A button held down while
touching still erases as before. Settings, Test the pen buttons, shows what a pen sends.

## Palm rejection

A hand resting to write must never move, zoom or select. Agreed 2026-12-04, from
recordings of real note taking:

- While the pencil is near, finger drags are ignored.
- For 1 second after writing, finger taps and pinches are ignored. One finger still
  scrolls once dragged about 45 dp up or down.
- When the pencil arrives, whatever a touch did in the second before is undone, except
  a clear scroll like the one above, a clear pinch (the two fingers spreading or closing
  about 45 dp over more than a moment) or a double tap.
- For 10 seconds after writing, a touch that begins where the writing hand rests (to
  its side of the tip, from about 70 dp above downward) makes no taps or double taps,
  and scrolls only after the longer drag. Pinching still works. The side follows the
  Writing hand setting.
- A lone finger must move a little before the page does.
- A touch the system cancels is undone.
- Tool pop-ups: for 10 seconds after the pencil, a finger outside one neither closes
  it nor reaches the page (the pencil still does); for 1 second, fingers inside it are
  ignored too.
- Three or more contacts are a hand until all of them lift.
- The navigation bar is hidden while a note is open.

With the Text tool, one finger tap on empty page starts a new box, so double tap does
not zoom there.

## Scrolling

A finger flick coasts, with Android's own deceleration. A touch that stops a moving page
does nothing else: no tap, no selection. The pencil touching down stops it too. Scrolling
should feel as good as in the best apps on the device.

## Selecting several items

The same for notebooks, pages, Recently deleted and any list added later: long press starts selecting,
taps then add and remove, **Select all** takes everything shown, and dragging a selected
item moves the whole selection. Back or the close button ends it.
