# Rend Timeline Format

Rend Companion records every `tool_export.json` the game writes as a compact time series, and
Project Rend replays that series on the desktop. This is the file format both sides agree on.

## Why replay raw exports instead of computing on the phone

The phone records the export itself, losslessly, and leaves all interpretation to the desktop.
Rend's Run Monitor extraction is thousands of lines that change with every game build; a Kotlin
copy would drift. Replaying raw exports means a desktop update that
learns a new field can read it out of history recorded before that update shipped.

## Files

**The sync file.** The companion keeps one file, `rend_timeline.json.gz`, and rewrites it after
each new reading, so what the sync tool uploads is never more than one export behind. It holds the
readings of the last 7 days by default (1 or 3 days on the screen's Sync File Holds): the desktop is
the long-term store and remembers the newest reading it replayed, so the phone only has to bridge
the time the computer is off. Readings older than the window are trimmed in batches (once an eighth
of the window is past due), and the first reading kept becomes a full export. A companion restart
reopens the file and keeps appending.

Rend reads each account's newest reading as that account's export, so a trim never drops one: when
the phone plays more than one account, the newest reading of an account not read within the window
stays too, as a full export ahead of the window, until that account is read again or the reading
is 90 days old.

Why a window and not everything: Drive has no append, so the sync tool uploads the whole file each
time it changes. The file is about 80 KB for its opening export plus 1 to 3 KB per later reading
(gzip), roughly 0.5 MB per day held: about 4 MB at 7 days, re-uploaded every few minutes. Ninety
days in this file would be about 45 MB per upload.

The file is one gzip stream kept open on the phone: each reading compresses only its own JSON onto
the stream with a sync flush, and a write is that compressed body plus a fixed tail (the closing
`]}` as a stored final block, then the gzip trailer). Earlier readings are not serialized or
compressed again between trims. Any gzip reader sees one ordinary stream. Writes go to
`.rtl-writing.tmp` first and are renamed into place, so a sync tool never reads half a file.

**The archive.** Each reading also goes to a private 90-day archive in the app's own storage, which
no sync tool sees: one file per UTC day (a new one after a restart), named
`rend_timeline_<yyyyMMdd-HHmmss>.json.gz` (UTC, the first frame's read time). It is a true append:
each reading adds only its own compressed bytes to the end of the day's file. A growing archive
file has no gzip tail; Send Archive To Sync Folder writes a finished copy of each day (tail added)
into the sync folder, where Rend reads them like any dated segment. Sent copies stay in the sync
folder for 3 days, then the companion removes them.

The names deliberately do not look like `tool_export.json`, so no Rend version mistakes a timeline
for an export. Dated files from earlier companion builds (per hour or per day) are removed from the
sync folder and from beside the export once a day old.

By default the output folder is `Download/RendCompanion`, and the companion copies each
`tool_export.json` that parsed into it too. The player's FolderSync pair then syncs that folder
with no filters and no `Android/data` grant. A player can keep the output beside the export
instead; that pair needs one extra include filter: `File Name Contains rend_timeline`.

## Segment contents (version 1)

A segment is gzip of UTF-8 JSON:

```json
{
  "format": "rend-timeline",
  "v": 1,
  "app": "1.0.0",
  "segment": "20261130-210631",
  "frames": [
    { "seen": 1764536791000, "full": { "...": "the whole export, as the game wrote it" } },
    { "seen": 1764536851000, "ops": [["s", ["CurrentWave"], 812], ["d", ["Gone"]], ["t", ["List"], 3]] }
  ]
}
```

- `seen`: when the companion read the frame (ms). The export's own `ExportedAt` stays inside the
  frame and remains the authority for when it was written.
- The first frame of every file is `full`, so each file decodes on its own. A later frame
  is `full` too when the export belongs to another Tower ID than the frame before, so one
  account's frames are never diffed from another's.
- Frames are in `seen` order. Readings a trim held for other accounts come first, each `full`.
- Every other frame is `ops` against the previous frame of the same segment, applied in order:
  - `["s", path, value]` sets `path` to `value`. The parent always exists; an array index equal to
    the array length appends.
  - `["d", path]` deletes an object key.
  - `["t", path, n]` truncates an array to length `n`.
- A path is an array of object keys (strings) and array indices (numbers).
- Numbers are written with the export's own digits, so parsing a reconstructed frame gives exactly
  the numbers parsing the original export gives.
- A frame is recorded only when `ExportedAt` changed; an identical rewrite is skipped.

Readers must ignore unknown top-level fields and must refuse a segment whose `v` they do not know.
