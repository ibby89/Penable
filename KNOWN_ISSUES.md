# Known issues and deferred work

To be revisited once the main milestones are done, unless marked otherwise.

## To fix

- **Scanned PDFs cannot be searched.** Pages that are pictures hold no text; search
  says so. Needs OCR. Proposed (not yet decided): an optional, on-device download so
  the app stays under 5 MB; test accuracy on vocalised Arabic before committing.
- **Double tap to reset zoom.** When zoomed in or out, double tap should bring the
  page back to 100% of the view (fit width). Must not clash with double tap on a
  text box, which edits it: reset only on a double tap elsewhere. A second double tap
  returns to the previous zoom (agreed).
- **Pencil double tap and squeeze.** Needs OPPO's Pencil SDK and a developer account.
  Deferred until all milestones are complete.

## Limits noted while building

- Selecting and copying PDF text uses Android's engine, so copied Arabic can come out
  scrambled. Search uses our own reader (`core/pdf/PdfText.kt`); selection could too.
- Some PDFs (for example from Android's PDF writer with some Arabic fonts) do not
  record every letter, so words in them can be missed.
- Protected PDFs can only be shared flattened.
- A PDF with annotations from another app is stored twice (original and display copy).
- Files over 100 MB are untested.
- Pen lift on a 3,000-stroke page is about 9 ms at the 90th percentile (budget 8.3 ms).

- A lasso selection holding text or pictures cannot be turned freely (pictures turn in
  quarter turns), and cannot be dragged to another page: cut and paste it.
- Pictures are shown at up to 2048 pixels a side, so very large originals look soft
  when zoomed far in.
- See-through parts of a picture become white in a selectable-text PDF.
- The lasso's long-press menu has Paste only; pictures are added from the toolbar.
- After pictures are deleted, the next start reads every page once to remove unused
  files; not yet timed on a large library.
- Not yet tested by hand: photo picker, camera, file picker, drag and drop, hover
  preview and the pencil swipe choices.

## To confirm

- Final app name, OPPO SDK, Arabic wording of the interface.
