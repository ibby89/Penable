# Known issues and deferred work

To be revisited once the main milestones are done, unless marked otherwise.

## To fix

- **Scanned PDFs cannot be searched.** Pages that are pictures hold no text; search
  says so. Needs OCR. Proposed (not yet decided): an optional, on-device download so
  the app stays under 5 MB; test accuracy on vocalised Arabic before committing.
- **Double tap and squeeze on the pencil's body.** Needs OPPO's Pencil SDK and a developer account.
  Deferred until all milestones are complete.

## Limits noted while building

- Selecting and copying PDF text uses Android's engine, so copied Arabic can come out
  scrambled. Search uses our own reader (`core/pdf/PdfText.kt`); selection could too.
- Some PDFs (for example from Android's PDF writer with some Arabic fonts) do not
  record every letter, so words in them can be missed.
- Protected PDFs can only be shared flattened.
- A shared notebook leaves out the passwords of its protected PDFs; Penable asks for them on
  opening. Version 0.0.3 and older cannot ask, and show those pages blank.
- A PDF with annotations from another app is stored twice (original and display copy).
- Files over 100 MB are untested.
- Pen lift is about 9 ms at the 90th percentile on one 3,000-stroke page, and about 11 ms
  with several such pages loaded (budget 8.3 ms).

- A selection cannot be dragged to another page: copy and paste it.
- Search highlights on a turned typed box are upright rectangles around each match.
- Pictures are shown at up to 2048 pixels a side, so very large originals look soft
  when zoomed far in.
- See-through parts of a picture become white in a selectable-text PDF.
- The lasso's long-press menu has Paste only; pictures are added from the toolbar.
- After pictures are deleted, the next start reads every page once to remove unused
  files; not yet timed on a large library.
- Not yet tested by hand: photo picker, camera, file picker, drag and drop, hover
  preview and the pencil swipe choices.

- Highlighter lines snapped by draw and hold are ink, not shapes: double tap does not
  open them (the lasso does).

- Backups with a password made by 0.0.4 or later do not open in 0.0.3 or older, whose keys are
  weaker. Older backups open in every later version.
- The backup password is kept in the app's private storage, so automatic backups can use
  it. PDF passwords are kept there too.
- Automatic backup runs when the library screen is left, not on a timer.
- Library search reads each page as it goes (PDF words are kept after the first time);
  not yet timed on a large library. It lists the first match on each page.
- Screen readers reach typed boxes, pictures and shapes, not handwriting. They cannot
  move or resize objects yet.
- On ColorOS, tapping a `.penable` (or older `.reanotes`) file in My Files does not offer Penable (it hides the
  file's name from apps). Use Share there, or New, Penable file inside the app.
- Not yet tested by hand: TalkBack gestures and spoken output, and keyboard shortcuts.

## Notability import

- The format is unpublished; tried on 299 notes from versions 8 to 16, compared with
  Notability's own PDF exports.
- Fonts show as Sans. Text typed on the page is placed approximately.
- Not imported: audio, highlights on a PDF's own text, drawing attached to pictures,
  captions, empty trailing pages, empty folders in a zip.
- Ruled lines are paler than Notability's. Pages with no PDF are always 803 pt tall.
- Not yet tried: a zip or backup made by Notability itself.

## Release

- No F-Droid release until the OPPO Pencil features are in (M7 stage).

## To confirm

- Final app name, OPPO SDK, Arabic wording of the interface.
