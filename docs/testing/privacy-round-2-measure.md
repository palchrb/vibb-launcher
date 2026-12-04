# Privacy round 2: measuring the Jelly's traffic

Step 1 of PLAN item 10. Numbers from the owner's Jelly Star come before any design: Android 16, Play services, no
Google account, Vibb One as Device Owner with the web filter on, debloat batch 1 disabled. There is no root and no probe
app. The owner runs adb from the Pi and pastes the output back. Round 1 is design 126, which left the per-app DNS report
for later.

## 1. What we learn, and what we can't

We learn:
- which packages send and receive data, how much, and whether the app was in front or in the background
  (`dumpsys netstats`, per app id);
- when they do it, in 2-hour steps;
- how often they wake the phone (alarm wakeups) and how many jobs they keep (job scheduler);
- the hosts, as far as that goes without root (§5, optional).

Without root we can't learn:
- **which app talked to which host.** Vibb's filter sees names but not the app that asked (it reads only the UDP
  packet, `KidVpnService.kt:562-566`). netstats sees apps but not hosts.
- **who is who inside a shared app id.** Play services and Google Services Framework are one line, and id 1000 is
  Android itself together with several system apps.
- anything finer than 2 hours, or the content (TLS).
- **names that go around the filter.** Vibb One and Google's key provisioning are outside the tunnel
  (`KidVpnService.kt:303-313`). Android's connectivity check binds to the Wi-Fi directly. An app with its own secure
  DNS or fixed addresses asks the filter nothing.
- parts of the modem and GPS chip that talk on their own (assisted GPS). They show up as a system id at most.

## 2. What Vibb already records

- **The Web Filter page's Blocked Activity › Keep a log** (nb "Blokkert aktivitet" › "Før logg"), off by default. When
  it is on, it records each name a list blocks, at most once per name per 10 minutes. It doesn't record the app, and
  it keeps entries 7 days. The page shows the newest 200 (`BlockedEventLog.kt:12-14,60-70`, `KidVpnService.kt:592-598`,
  `server/src/retention.rs:13`, `server/src/handlers/device_pages.rs:2052-2056`). It never records a name that passes,
  and push (FCM) names are never blocked, so they never appear (`DnsFilterEngine.kt:67-69`).
- Nothing else. Vibb One reads no network statistics today.

## 3. Once, before the first window

1. Connect adb the way you did for the earlier Jelly checks, over USB or with `adb pair`/`adb connect`. In the PWA,
   switch Advanced › Restrictions › "Block USB debugging" off while you work and back on after. adb is needed only at a
   window's start and end.
2. In the PWA, on this phone's Web Filter page, switch on "Ads & tracking" (Reklame og sporing) and "Keep a log".
   "Ads & tracking" is on by default only for phones added after design 126 (`server/src/handlers/devices.rs:652`).
3. On the Pi:
   ```
   mkdir -p ~/vibb-measure && cd ~/vibb-measure
   adb shell getprop ro.build.version.release > versions.txt
   adb shell getprop ro.build.version.security_patch >> versions.txt
   adb shell dumpsys package com.google.android.gms | grep -m1 versionName >> versions.txt
   adb shell dumpsys package me.vibb.launcher | grep -m1 versionName >> versions.txt
   adb shell pm list packages -d | sort > disabled.txt
   adb shell pm list packages -s -u | sort > system-all.txt
   adb shell pm list packages -s | sort > system-installed.txt
   comm -23 system-all.txt system-installed.txt > uninstalled.txt
   ```
   Check that `disabled.txt` still holds batch 1 (28 packages). `uninstalled.txt` should be empty unless something was
   removed for the user.

## 4. The windows

- **A, idle**: 24 h at home on Wi-Fi with the screen off and nobody using the phone. It goes on the charger at night
  as usual.
- **B, a normal day**: 24 h of ordinary use, with the same commands.
- **Later**: A again after each debloat batch or round-2 change, so the tables compare.

During a window, don't reboot the phone (that resets the alarm counts), update Vibb or change the filter. Note the
charging times and anything unusual. With a SIM in, MOBILE rows appear beside WIFI.

### 4.1 Start

```
W=A        # B for the normal day
mkdir -p ~/vibb-measure/$W && cd ~/vibb-measure/$W
echo $(( $(date +%s) / 7200 * 7200 + 7200 )) > start
date -u -d @$(cat start)
adb shell dumpsys alarm > alarm-start.txt
```

`start` is the next 2-hour mark (netstats counts in 2-hour steps). Disconnect adb afterwards.

### 4.2 End

Run this as close to start + 24 h as you can. 4.2 and 4.3 go in one terminal.

```
W=A; cd ~/vibb-measure/$W
S=$(cat start); E=$((S + 86400))
adb shell dumpsys alarm > alarm-end.txt
adb shell dumpsys netstats --poll > /dev/null
adb shell dumpsys netstats --full --uid > netstats.txt
adb shell cmd package list packages -U -u > uids.txt
grep -c "Uid stats:" netstats.txt
```

The last line prints `1`. If it prints `0`, say so, but don't paste `netstats.txt`: it holds Wi-Fi names.

### 4.3 The tables

1. Traffic per app id and package, the 40 largest:
   ```
   awk -v S=$S -v E=$E '
     /Uid tag stats:/ { u = 0 }
     /Uid stats:/ { u = 1 }
     u && / uid=-?[0-9]+ set=/ {
       t = "?"; if (match($0, /type=[A-Z_0-9]+/)) t = substr($0, RSTART + 5, RLENGTH - 5)
       match($0, / uid=-?[0-9]+ set=[A-Z_]+/); split(substr($0, RSTART + 1, RLENGTH - 1), f, /[= ]/)
       k = f[2] " " f[4] " " t; next }
     u && /st=/ {
       st = rb = tb = 0
       for (i = 1; i <= NF; i++) { n = index($i, "="); x = substr($i, n + 1) + 0
         if (substr($i, 1, n) == "st=") st = x; else if (substr($i, 1, n) == "rb=") rb = x; else if (substr($i, 1, n) == "tb=") tb = x }
       if (st >= S && st < E) { rx[k] += rb; tx[k] += tb } }
     END { for (k in rx) if (rx[k] + tx[k] > 0) printf "%s %.0f %.0f %.0f\n", k, rx[k] / 1024, tx[k] / 1024, (rx[k] + tx[k]) / 1024 }
   ' netstats.txt > traffic.txt
   awk 'NR == FNR { sub(/^package:/, ""); split($0, a, " uid:"); u = a[2]
          if (!(u in p)) { p[u] = a[1]; c[u] = 0 } else c[u]++; next }
        { n = ($1 in p) ? p[$1] (c[$1] ? "(+" c[$1] ")" : "") : "-"; print $0, n }
   ' uids.txt traffic.txt | sort -k6,6nr | head -40 > table.txt
   ```
   The columns are: app id, set (DEFAULT = background, FOREGROUND = in front), network, KiB in, KiB out, KiB total, and
   the package (`(+N)` = N more packages on the same id). Look for system, Google and vendor packages with DEFAULT
   traffic, in window A above all. Vibb One's own line (its sync, the filter's DNS) is ours. The app ids below 10000:

   | id | what |
   |---|---|
   | 0 | the kernel and root daemons |
   | 1000 | Android itself and the system apps on its id |
   | 1001 | telephony |
   | 1010 | Wi-Fi |
   | 1013 | media |
   | 1021 | GPS |
   | 1073 | the network stack (the connectivity check) |
   | -4 | apps removed since |
   | -5 | tethering |

2. When the 5 largest ids talk, as `hours from start:KiB`:
   ```
   for U in $(awk '!s[$1]++ { print $1 }' table.txt | head -5); do
     printf '%s  ' "$U"
     awk -v S=$S -v E=$E -v U=$U '
       /Uid tag stats:/ { u = 0 }
       /Uid stats:/ { u = 1 }
       u && / uid=-?[0-9]+ set=/ { m = index($0, " uid=" U " set=") > 0; next }
       u && m && /st=/ {
         st = b = 0
         for (i = 1; i <= NF; i++) { n = index($i, "="); x = substr($i, n + 1) + 0
           if (substr($i, 1, n) == "st=") st = x; else if (substr($i, 1, n) == "rb=" || substr($i, 1, n) == "tb=") b += x }
         if (st >= S && st < E) h[(st - S) / 3600] += b }
       END { for (k in h) printf "%d:%.0f\n", k, h[k] / 1024 }
     ' netstats.txt | sort -n | tr '\n' ' '
     echo
   done > hours.txt
   ```
   Look for a steady talker (every 2-hour step) as against a few bursts.

3. Alarm wakeups in the window, the 20 largest:
   ```
   awk '/ running, [0-9]+ wakeups/ { k = $1; if (k == "*ACTIVE*") k = $2
          w = $0; sub(/.* running, /, "", w); sub(/ .*/, "", w)
          if (FILENAME == ARGV[1]) a[k] = w; else if (w - a[k] > 0) print w - a[k], k }
   ' alarm-start.txt alarm-end.txt | sort -nr | head -20 > wakeups.txt
   ```
   Look for vendor or Google packages that wake the phone hundreds of times a day.

4. Jobs for the 10 largest packages, with adb still connected:
   ```
   for P in $(awk '{ sub(/\(.*/, "", $7) } $7 != "-" && !s[$7]++ { print $7 }' table.txt | head -10); do
     adb shell dumpsys jobscheduler $P > jobs-$P.txt
     echo "$P jobs=$(grep -o 'JOB #[^:]*' jobs-$P.txt | sort -u | wc -l) net=$(grep -c 'Required constraints:.*CONNECTIVITY' jobs-$P.txt)"
   done > jobs.txt
   ```
   `jobs` is the number of jobs the package keeps scheduled. `net` is how many of them need a network.

### 4.4 Optional: a day before batch 1

Android keeps per-app history for weeks, so `netstats.txt` from 4.2 may still hold a day before batch 1
(2026-11-23). To check how far back it goes:
`date -u -d @$(grep -o 'st=[0-9]*' netstats.txt | cut -d= -f2 | sort -n | head -1)`.
If it reaches back, set `S=$(date -u -d '2026-11-21 00:00' +%s); E=$((S + 86400))` and run 4.3 step 1 again, writing
`table-pre.txt` instead of `table.txt`. This gives traffic only, with no alarms or jobs. Note what the phone did
that day, if you remember.

## 5. Hosts (optional)

- **a. Vibb's log** (§2): after a window, copy the names from the Web Filter page's Blocked Activity. It holds only
  names a list blocked, and no app.
- **b. The router's or a Pi-hole's DNS log** for the phone's address: it sees only what goes around Vibb's filter
  (Vibb One, key provisioning, Android's connectivity check). The filter sends its own lookups encrypted to the DNS
  provider, so they don't show here. The list is small and clean.
- **c. Every name that passes the lists**: set up a resolver at home with a query log (AdGuard Home, for example) and
  make it Vibb's Custom server (Settings › Web Filter). It needs DoT or DoH with a certificate the phone trusts, plus
  a backup. It applies to every phone, its log has no app, and it works only on the home Wi-Fi. Set it back after the
  window.
- **d. Open connections per app id**, if adb may read them (Android 16 may refuse; if so, skip this). It needs an
  hour or two on adb. Charging over USB changes idle behaviour, so don't do it during window A.
  ```
  while sleep 60; do adb shell cat /proc/net/tcp /proc/net/tcp6 /proc/net/udp /proc/net/udp6 | awk '$4 == "01" { print $3, $8 }'; done >> conns.txt
  # Ctrl-C after a while, then:
  sort conns.txt | uniq -c | sort -nr | head -60 > conns-top.txt
  ```
  Each line is a remote address (hex) and an app id; the decoding is on our side.

## 6. Paste back

For each window (A, B):
1. `table.txt`
2. `hours.txt`
3. `wakeups.txt`
4. `jobs.txt`
5. the window's start (`date -u -d @$(cat start)`) and when the phone was charging

Once: `versions.txt`, `disabled.txt`, `uninstalled.txt`.

Optional: `table-pre.txt`, `conns-top.txt`, and the names from §5. From window B, send only system, Google and
vendor names, not the child's sites.

Never paste `netstats.txt`, `alarm-*.txt`, `jobs-*.txt` or `uids.txt` themselves. Before pasting, look for and strip
Wi-Fi names, coordinates, account names, phone numbers, and IMEI or serial numbers. The files listed above shouldn't
hold any.
