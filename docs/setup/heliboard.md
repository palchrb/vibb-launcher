# HeliBoard: the phone's keyboard

Design 154 rev 3. HeliBoard (F-Droid, no internet permission) becomes the phone's keyboard by itself once it is
ticked; Vibb hides Gboard and Google Voice Typing while it is (Voice Typing stays while an accessibility service such
as TalkBack is on), and puts HeliBoard back at once if the default moves. No swipe typing (no open library yet).

## Once

1. PWA: Apps › add from F-Droid, `helium314.keyboard`. Device › Apps › HeliBoard: Tillatt on. Vibb installs it and
   makes it the keyboard; it stays off Home.
2. On the phone, in a pause (or the setup hold): Oppsett.
   - Tastatur, if listed (a first install inside a pause): Åpne › HeliBoard on.
   - Ordbok: Åpne. Vibb fetches the Norwegian dictionary through the server; HeliBoard asks "Add dictionary" - OK,
     then Back, then Gjort.
   - Tastaturspråk, if listed (only when the phone's language isn't the one you want): first turn off "Lås telefonens
     språk" (Device › Advanced › Restrictions), then Åpne › add English (or Norsk bokmål), then turn it back on. A long
     press on the space bar switches.

## Good to know

- With Gboard hidden the phone has no spell checker; HeliBoard still suggests and corrects.
- In a pause Gboard is back - switched off, or still on if it was on before (hiding doesn't always switch it off: never on 14, and not on 16 after a pause where it was on; a Device Owner can't write that setting, emulator.md §6da); Vibb keeps HeliBoard the default either way, and switching to Gboard lasts until the pause ends.
- "HeliBoard ber om nett": a release asking for the internet - Vibb uses the phone's own keyboard until a release
  without it. "HeliBoard har feil nøkkel": remove it and install it from Apps.
- The kid may open HeliBoard's own settings (theme, layout, languages); a removed language or dictionary is put back
  the same way.
- Google's closed swipe library can be loaded by hand in HeliBoard › Gesture typing in a pause; Vibb doesn't help.
