# 147 - Music: episode titles in a series list, and Sonos failure reasons

Checked on Android 14-17; nothing here depends on the version.

## 1. Long titles in the episode list

Finding (owner's Jelly Star photo, 320 dp): every episode of "Kokosbananas" starts with the series name, the row title
was one line with an ellipsis, so every row read "Kokosbananas ..." and the part that tells them apart was cut. The
header above the list already shows the series name.

Rule (`logic/RowTitle.kt`, `rowTitle`; display only, in `ListRowView`):
- Drop only a REPEATED name: "<name> <separator> <own title>", the separator one of `- – — : | ·` with optional space
  before it and space after it: "Serie - Tittel" -> "Tittel", "Serie - Serie og X" -> "Serie og X" (case-insensitive,
  both trimmed).
- A title that merely starts with the name is the episode's own title and stays whole (the owner, 2026-11-30, of the
  Kokosbananas episodes, all "Kokosbananas og ..."): "Serie og hemmeligheten", "Serie 3: Tittel", "Serie, Tittel",
  "Ole-Bole", "Pippi's eventyr". Rev 1 stripped after whitespace too and would have shown "og hemmeligheten"; fixed
  before rc.6 was signed.
- The full title also stays when the name is blank, the title doesn't start with it, or nothing with a letter or digit
  would remain.
- The row title takes up to 2 lines (ellipsis after); the row is `heightIn(min = 56.dp)` in a `LazyColumn`, so it grows;
  nothing assumes a fixed height (`rowBadge` is a string). The sub-line stays one line.
- The favourites list (`named = true`) strips relative to each row's own entry.
- When every row is downloaded (the list line says "Alle lastet ned": `summary == OfflineSummary.All`, the one
  value both read; `showRowDownloadMark` in `logic/Offline.kt`) the rows drop their download mark, so the title gets
  the width; TalkBack gets "downloaded" from that line. With only some downloaded the marks stay. The favourites list
  has no such line (`summary = null`), so its marks stay.

Stays full-title: the player, notifications, the launcher bridge, Sonos/DIDL metadata (the DIDL is not touched).

vibb (`pipewire`, `pi/web/app.js`): the episode list shows `ep.title` as is, no prefix stripping, no line limit
(the CSS truncates only the sub-line). Nothing conflicts; stripping is ours.

## 2. Sonos failure reasons

In a release build R8 renames our own exceptions, so `GroupVerbs: ... didn't join (p6)` couldn't be read.
`sonos/FailureReason.kt`, `failureReason(t)`, used at every `sonos/` log site that logged `javaClass.simpleName`
of a caught exception (the log text is otherwise unchanged; `SonosSocket`, `SsdpScanner` and `Soap.kt:126` handle
platform exceptions only and keep it):
- `UpnpFault` -> "upnp fault 714", plus " (description)" when present and at most 40 characters.
- `SpeakerUnreachable` -> "unreachable", plus " (SocketTimeoutException)" when the cause is a java/javax/android
  class; never the message (it can carry the speaker's LAN address).
- `UnknownUid` -> "unknown speaker"; `StorytelUnavailable` -> "storytel unavailable <short code>"; `ShareRefused` ->
  "share refused"; `NotInQueue` -> "not in queue"; other `SonosException` -> "sonos error".
- Anything else: a java, javax, kotlin or android class keeps its simple name; any other class (ours, okhttp's) is
  "app error", since R8 would rename it.
