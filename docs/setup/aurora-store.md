# Aurora Store: Play apps updated without a Google account

Design 150 rev 3. Aurora Store (F-Droid, anonymous login) installs and updates Play apps such as Vipps. The kid never
sees it: it is never on Home or in the drawer and stays suspended, a pause too. Updates are by hand only, from Vibb's
Settings (Aurora can't update unattended: emulator.md §6cu).

## Once

1. PWA: Apps › add from F-Droid, `com.aurora.store`. Device › Apps › Aurora Store: Tillatt on. Vibb installs it.
2. On the phone, in a pause (or the setup hold): Oppsett › Aurora › Åpne: Install unknown apps On. The PWA's
   "Aurora mangler tilgang" goes once it is on.
3. Vibb's Settings › Installer fra Aurora, the parent PIN: Aurora opens for 15 minutes. Anonymous login; install the
   app (Vipps); confirm Android's prompt. Leave Aurora's own update settings at their defaults.
4. PWA: tick the new app on Device › Apps.

## Updates

Now and then: Settings › Installer fra Aurora, PIN, Aurora › Updates › update. Android 14-16 install without a prompt;
Android 17 asks once per app. "Avslutt nå" in the notification (or the row) ends it; it also ends by itself after
15 minutes, at a reboot, a time rule or a pause.

## Good to know

- The row is there only while Aurora is installed from the catalog with the catalog's key and ticked.
- While it is open, both "install unknown apps" restrictions are off for the whole phone; whatever another app
  installs then is blocked and hidden, and shows in the PWA.
- Play's own install mode and Aurora's are one at a time.
