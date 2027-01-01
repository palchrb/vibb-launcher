#!/bin/sh
# The parent's app icons (design docs/design/14-app-display.md) and music category icons (design 21):
# Material Symbols Rounded, filled, 24 px, from google/material-design-icons pinned to one commit and
# checked by SHA-256 (Apache License 2.0, compatible with GPL-3.0). Run from the repository root after
# changing contracts/core/app_icons.json or contracts/music/music_icons.json (a new icon also needs its hash below).
# Needs curl, sha256sum and python3. Writes:
#   launcher/app/src/main/res/drawable/app_glyph_<key>.xml   (Android vectors, white)
#   launcher/app/src/main/java/com/kidslauncher/mdm/appdisplay/AppGlyphs.kt   (the launcher's table)
#   launcher/app/src/main/assets/licenses/Apache-2.0.txt
#   server/static/app-icons/<key>.svg and LICENSE.txt   (the PWA's preview; also Meldinger's sms and the Tilgang
#   switches' location_on, mic and contacts, design 127 step 2 - ACCESS_GLYPHS below)
#   server/src/app_icons.rs   (the server's table)
#   server/static/music-icons/<key>.svg and LICENSE.txt, server/src/music_icons.rs   (music categories)
#   music/app/src/main/res/drawable/music_glyph_<key>.xml, music/.../ui/MusicGlyphs.kt,
#   music/app/src/main/assets/licenses/Apache-2.0.txt
#   (the music app's category glyphs and table, design 21 step 2)
#   launcher/app/src/main/res/drawable/lock_glyph_<key>.xml   (the time-rule screen's icon per lock kind,
#   design 34 P6; LOCK_GLYPHS below - not a parent choice, so not in app_icons.json)
#   launcher/app/src/main/res/drawable/torch_glyph_<key>.xml   (the flashlight's tile and lock button, design 41;
#   TORCH_GLYPHS below)
#   launcher/app/src/main/res/drawable/clock_glyph_<key>.xml   (the lock's timer tile and its Stopp button, design 42;
#   CLOCK_GLYPHS below)
#   launcher/app/src/main/res/drawable/shortcut_glyph_<key>.xml   (Snarveier's buttons and picker, design 99;
#   SHORTCUT_GLYPHS below)
#   launcher/app/src/main/res/drawable/ic_wifi_signal_<0..4>.xml   (the Wi-Fi page's signal bars, 2026-11-20;
#   WIFI_SIGNAL_GLYPHS below)
#   launcher/app/src/main/res/drawable/ic_stat_follow.xml   (Følg's notice in the status bar, design 167; STAT_GLYPHS below)
#   launcher/app/src/main/res/drawable/ic_kid_call_<key>.xml   (Siste's incoming and outgoing calls, design 106;
#   CALL_GLYPHS below)
#   launcher/app/src/main/res/drawable/ic_kid_<key>.xml   (Home's built-in tiles Telefonbok, Innstillinger and Meldinger,
#   2026-11-17; BUILTIN_GLYPHS below) and server/static/app-icons/sms.svg (Meldinger's own glyph in the PWA's preview,
#   not a parent choice, so not in app_icons.json)
#   music/app/src/main/res/drawable/player_glyph_<key>.xml   (the music player's 15 s back / 30 s on and the favourite
#   heart, design 50; PLAYER_GLYPHS below)
# Every converted file says what it was converted from (Apache-2.0 §4(b)).
set -eu
COMMIT=737e3324305806514d7909874fa1818ae1808232
BASE="https://raw.githubusercontent.com/google/material-design-icons/$COMMIT"
LICENSE_SHA256=58d1e17ffe5109a7ae296caafcadfdbe6a7d176f0bc4ab01e12a689b0499d8bd

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# name sha256 (symbols/web/<name>/materialsymbolsrounded/<name>_fill1_24px.svg)
cat > "$work/hashes" <<'HASHES'
chat ac0e5b39cb2ee236b6bcb296b566376fa30a50ef2b4434c170f49dfff7c174c1
mail dfbbc2052a050c40acb282a2dc6e001fe3de775e6457b7e30b50f92fe990d50a
photo_camera 0cf0ef91a871a6832f63d7a1e5dd4c544dd6a59c7ff8fa7145502e5fc2934170
photo_library 50540e191b262b34d4ba4eecb28fb3d3c0542fdfb61b1ba801039dd9fe20483f
music_note 6678b23e4e6ef7e9d46362d9085d7e704eeda30adee2d7cb42a3930d3342b11a
play_circle a74a026d1331d38a020ddc573c0373e9df3dba2df44d6874dde41c3004681c1f
sports_esports ac20652b182bf7f5b45b2979a42381f487c291d94f04772f876f93b2d3e9d868
menu_book 5c777c23b8535d621de7d5c2edaed226613d5864b84e8e9118beac596e615e69
school 646355683fd4f5e651793944f437e638fb6838934eb948d422453b283ff4ef7a
calculate 30b1a7b139eadb0399036182f6de17ab1df0e0b897923d75b57d678b858f11cc
map 70e4fd49ccc2aee882fa0c0ba083852600fc23f1e72528df73343957d987c9b7
calendar_month 175e8905d380b73158673f4b22cb536513173a754725291119e99b7da1856fb5
alarm cf52ab6e68ad2b4fb9834538f768cd843a63e260403525bad913d0c1609291e1
public 5b8ad24e63e4a2f601728fe0e589df9ca943b813ad24a71635c803a677e1ecc0
partly_cloudy_day 4c0249ace5744a708b6e5494cca17b47000b4351bf19a24b8bb41dc6aa763cc7
star 513a0f450ac62c6bdc6c6cb8701896ea4ac7a82121b9e19cc52596fd7ce3b5fc
mic 35668638b23e0e8f673968ae1c563d9d0018cfdd1a0fbf0443bdc0ead485d857
auto_stories 487622ef27ff77b3f123634a2d17e7fbc74d126c2df185c8be05ccd41c247080
bedtime 74fe4e593f84e6ef3f6ff4502c9426f475bb649ca3f89513345f82405569ab15
headphones 295c9e92c51e0d7fe1129e2a9184b83f274817a90226911d1f256bac9f039386
radio 5686047f051891d1df54e6a1c048065361b1be6e0ee82023b8e4ea1713220a92
piano c7c517a11672764378548932d7b658f7938fa6bf5ede4b26ea0f621dfbee175e
pets 36de9fdf4f0dd9b9df0240bd3a88ad26a648bfbffe8fd53caf1de4a8f4114fb9
favorite 279673095d422dc0ffc2352a92f48dcb063bc7da9680a4cf67329b9f3f256708
rocket_launch bbd73bab567e74f4dd1e10f3e31261ee927b5121484763e7b9ef19e324244ab9
hourglass_bottom 4de2c88bf639a1f5f114be2cdd2b2e36611500e8d3adb6d57402beae91b3aa17
flashlight_on 6ea0d1a366d4c9e4dbb60fafff51286ee563e5a03eb6541fe0071761283a7e5f
timer e177e5b0c620eab0719b917e234e542a4e90b6d3ca23ced23c28c0c79f092b16
stop 461106881100fa958bb90b2e1aae721e71f9f88b7de0b926c712b2c9c536c7a5
replay 8ebbd8bec5423bb2d56b49763b223451f2149b55968fc9f63df1dddbaaa7045f
forward_media 6129701a82b882a0092823ef3da19a857aa1ef891e7f158667cf7c671ec82855
volume_up 62300695b3e149d7f61f74721bea9e36876158c88248eb3fda6c80a2891b889d
vibration e7b61dca724f6c8acdd62c026fb7a1dc71e413ae0efb8d8e95fbdc849b32f451
airplanemode_active 4f2a2b08cde2d3cfc83ec879b50d0bbadabe41cc11973f377eddcad60cba2cfb
wifi f7c825d97360b22a97e7b5636fbf68ef08fab3de679811553d3eb07590163488
bluetooth 3736a6c4fb26629b36b2ca6e2f28e5a61a72a4419c1ad18bfcf66bac4490e2de
signal_cellular_alt b6f7db883b3ca6a83d115b3c3f3ab067ce05672575943936ac3345a31272c224
light_mode 2084e915cff8a24c5468765baf6b9d04ff560d06dcff6fde4cfe2df7590feaa2
more_time b30b77839a4137f89c5b620b71ec47676806e594aac5f55bad87486a9d58993e
screen_rotation bcbbb7089e485b84c04fbfe1ccfec5cda01aa2f198f82b2710ad4bd9f25216f0
call_received ded40fee193027c17c40f3782636bc2b2c96d05cffbfb707d8036bc354775547
call_made cc1bf7cef8167639587f0fea7cd6a03d0afecf322f0aa0e8cf33743dd4c9c90c
call 799229c2538fa32f883fd41afff038016cf0cbeed0ed84da4b6bc1a5653d3464
settings 349d48c9515c5cc92bfd22fc5cab61a6d9b90e680825edfa5f77e15f4b2265ef
sms 95c3e37542e516a28c7ee1227e81e4e6044cdee8b7b5de796d84931a7f5673fa
signal_wifi_0_bar 73aa4c46f926fd307bb232bc2dad4b8473eb6c7d194f36f7819fa13a01f3c03b
network_wifi_1_bar 613d5a7506a7a7318ef5680ff09d40f3e0660822b966d3adc1cd65204cb4b557
network_wifi_2_bar a5d650e375ba34d43a9447f19575b39257a63492a36375249993ba6ebb9f70fc
network_wifi_3_bar e19e989d39db0059a1ab970779607bb423312dc4325bcfd5d52620b75aa17a39
signal_wifi_4_bar 43bd8546ddc738ecf7bf66451f4af07fa188991e85177c3f63608364d1807ec4
location_on 2817b43e6e82faf9520126c4f61e2deb7de24bf177927f245f3125d0299e9574
contacts 19e3aece73c5b9af250f52c3d57cf2cc4fbe2be0edec182faa8667f9b0167f85
HASHES

while read -r name sha; do
    curl -sfL -o "$work/$name.svg" "$BASE/symbols/web/$name/materialsymbolsrounded/${name}_fill1_24px.svg"
    echo "$sha  $work/$name.svg" | sha256sum -c --quiet -
done < "$work/hashes"
curl -sfL -o "$work/LICENSE" "$BASE/LICENSE"
echo "$LICENSE_SHA256  $work/LICENSE" | sha256sum -c --quiet -

python3 - "$work" "$COMMIT" <<'PY'
import json, os, re, shutil, sys

work, commit = sys.argv[1], sys.argv[2]
table = json.load(open("contracts/core/app_icons.json"))
icons, colors = table["icons"], table["colors"]
music = json.load(open("contracts/music/music_icons.json"))
source = f"google/material-design-icons at {commit[:12]}"


def glyph_path(name):
    svg = open(os.path.join(work, f"{name}.svg")).read()
    if 'viewBox="0 -960 960 960"' not in svg:
        sys.exit(f"{name}: unexpected viewBox")
    paths = re.findall(r'<path d="([^"]+)"', svg)
    if len(paths) != 1:
        sys.exit(f"{name}: expected one path, found {len(paths)}")
    return paths[0]


def note_for(name):
    return (f'Converted from Material Symbols "{name}" (Rounded, filled, 24 px; {source}), '
            "Apache License 2.0")


def write_web_svg(directory, key, name):
    with open(f"{directory}/{key}.svg", "w") as out:
        out.write(f"<!-- {note_for(name)} (LICENSE.txt). Changed: white fill. Generated by scripts/material-symbols.sh. -->\n"
                  '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 -960 960 960" width="24" height="24">'
                  f'<path fill="#fff" d="{glyph_path(name)}"/></svg>\n')

os.makedirs("server/static/app-icons", exist_ok=True)
os.makedirs("launcher/app/src/main/assets/licenses", exist_ok=True)

for key, name in icons.items():
    d = glyph_path(name)
    note = note_for(name)
    with open(f"launcher/app/src/main/res/drawable/app_glyph_{key}.xml", "w") as out:
        out.write('<?xml version="1.0" encoding="utf-8"?>\n'
                  f"<!-- {note} (assets/licenses/Apache-2.0.txt).\n"
                  "     Changed: SVG to an Android vector, white fill. Generated by scripts/material-symbols.sh. -->\n"
                  '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                  '    android:width="24dp"\n    android:height="24dp"\n'
                  '    android:viewportWidth="960"\n    android:viewportHeight="960">\n'
                  '    <group android:translateY="960">\n'
                  f'        <path\n            android:fillColor="#FFFFFFFF"\n            android:pathData="{d}" />\n'
                  "    </group>\n</vector>\n")
    write_web_svg("server/static/app-icons", key, name)

# The time-rule screen's icon per lock kind (design 34 P6): screen time, bedtime, school. A custom
# rule's dot is a plain circle drawn by hand (lock_glyph_dot.xml), nothing converted.
LOCK_GLYPHS = {"hourglass": "hourglass_bottom", "bedtime": "bedtime", "school": "menu_book"}
# The flashlight (design 41): Home's tile and the lock's button, lit and dark - one glyph since 2026-10-23
# (the user: no struck-through "off" glyph; the disc's colours say the state), its file keeps the "on" name.
TORCH_GLYPHS = {"on": "flashlight_on"}
# The clock on the lock (design 42): the timer tile's glyph and its Stopp button.
CLOCK_GLYPHS = {"timer": "timer", "stop": "stop"}
# Snarveier (design 99 §3): the panel's buttons and the picker's rows - one glyph per item (the torch's is torch_glyph_on),
# Lyd's two modes; Lysstyrke one plain sun (2026-11-19: a tap opens the brightness sheet, no steps); Roter skjermen
# (design 157) the turning phone.
SHORTCUT_GLYPHS = {"sound": "volume_up", "vibrate": "vibration", "airplane": "airplanemode_active", "wifi": "wifi",
                   "bluetooth": "bluetooth", "mobile_data": "signal_cellular_alt", "brightness": "light_mode",
                   "more_time": "more_time", "music": "music_note", "rotate": "screen_rotation"}
# Siste in the phone book (design 106 §3.6): a call that came in and one the kid made.
CALL_GLYPHS = {"in": "call_received", "out": "call_made"}
# Home's built-in tiles (2026-11-17, the user: one Material Symbols set): Telefonbok the handset, Innstillinger the gear,
# Meldinger the bubble with dots (a parent-chosen "chat" app keeps the plain bubble). Also the time-rule screen's
# phone-book row and Meldinger's default look (AppDisplay.kt's MessagesLook, the server's MESSAGES_LOOK).
BUILTIN_GLYPHS = {"phone_book": "call", "settings": "settings", "sms": "sms"}
# The Wi-Fi page's signal bars (2026-11-20): level 0..4 as WifiSignal.kt maps it; ic_wifi_signal_<level>.xml.
WIFI_SIGNAL_GLYPHS = {"0": "signal_wifi_0_bar", "1": "network_wifi_1_bar", "2": "network_wifi_2_bar",
                      "3": "network_wifi_3_bar", "4": "signal_wifi_4_bar"}
# Følg's notice on the kid's phone (design 167 §6): the status bar's small icon, ic_stat_follow.xml.
STAT_GLYPHS = {"follow": "location_on"}
write_web_svg("server/static/app-icons", "sms", "sms")
# An app's Tilgang switches on its own page (design 127 step 2; the camera's is photo_camera, an app icon above): not a
# parent choice, so not in app_icons.json, and the PWA's alone.
ACCESS_GLYPHS = {"location_on": "location_on", "mic": "mic", "contacts": "contacts"}
for key, name in ACCESS_GLYPHS.items():
    write_web_svg("server/static/app-icons", key, name)
for prefix, glyphs in (("lock_glyph", LOCK_GLYPHS), ("torch_glyph", TORCH_GLYPHS), ("clock_glyph", CLOCK_GLYPHS),
                       ("shortcut_glyph", SHORTCUT_GLYPHS), ("ic_kid_call", CALL_GLYPHS), ("ic_kid", BUILTIN_GLYPHS),
                       ("ic_wifi_signal", WIFI_SIGNAL_GLYPHS), ("ic_stat", STAT_GLYPHS)):
    for key, name in glyphs.items():
        with open(f"launcher/app/src/main/res/drawable/{prefix}_{key}.xml", "w") as out:
            out.write('<?xml version="1.0" encoding="utf-8"?>\n'
                      f"<!-- {note_for(name)} (assets/licenses/Apache-2.0.txt).\n"
                      "     Changed: SVG to an Android vector, white fill. Generated by scripts/material-symbols.sh. -->\n"
                      '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                      '    android:width="24dp"\n    android:height="24dp"\n'
                      '    android:viewportWidth="960"\n    android:viewportHeight="960">\n'
                      '    <group android:translateY="960">\n'
                      f'        <path\n            android:fillColor="#FFFFFFFF"\n            android:pathData="{glyph_path(name)}" />\n'
                      "    </group>\n</vector>\n")

os.makedirs("server/static/music-icons", exist_ok=True)
for key, name in music["icons"].items():
    write_web_svg("server/static/music-icons", key, name)
shutil.copy(os.path.join(work, "LICENSE"), "server/static/music-icons/LICENSE.txt")

shutil.copy(os.path.join(work, "LICENSE"), "launcher/app/src/main/assets/licenses/Apache-2.0.txt")
shutil.copy(os.path.join(work, "LICENSE"), "server/static/app-icons/LICENSE.txt")

def argb(hex_rgb):
    return "0xFF" + hex_rgb.lstrip("#").upper()

with open("launcher/app/src/main/java/com/kidslauncher/mdm/appdisplay/AppGlyphs.kt", "w") as out:
    out.write("// Generated by scripts/material-symbols.sh from contracts/core/app_icons.json - don't edit.\n"
              "package com.kidslauncher.mdm.appdisplay\n\n"
              "import com.kidslauncher.mdm.R\n\n"
              "/** A tile colour: design 14's seed and [tile], one of the six tones (design 34 P1, `IconTones`; ARGB). */\n"
              "data class AppColor(val seed: Int, val tile: Int)\n\n"
              "/**\n * The parent's icon and colour choices for an app (design 14): Material Symbols Rounded, filled\n"
              " * (Apache-2.0, `res/drawable/app_glyph_*.xml`), and the tile colours. `AppGlyphsTest` checks them\n"
              " * against `app_icons.json`.\n */\n"
              "object AppGlyphs {\n"
              "    /** Icon key -> its white glyph. */\n"
              "    val ICONS: Map<String, Int> = linkedMapOf(\n")
    for key in icons:
        out.write(f'        "{key}" to R.drawable.app_glyph_{key},\n')
    out.write("    )\n\n    /** Icon key -> the Material Symbols name. */\n"
              "    val SYMBOLS: Map<String, String> = linkedMapOf(\n")
    for key, name in icons.items():
        out.write(f'        "{key}" to "{name}",\n')
    out.write("    )\n\n    /** Colour key -> seed and tile. */\n"
              "    val COLORS: Map<String, AppColor> = linkedMapOf(\n")
    for key, c in colors.items():
        out.write(f'        "{key}" to AppColor({argb(c["seed"])}.toInt(), {argb(c["tile"])}.toInt()),\n')
    out.write("    )\n}\n")

with open("server/src/app_icons.rs", "w") as out:
    out.write("//! Generated by scripts/material-symbols.sh from contracts/core/app_icons.json - don't edit. The\n"
              "//! parent's icon and colour choices for an app on the kid's launcher (design 14); the glyphs are\n"
              "//! `static/app-icons/<key>.svg` (Material Symbols Rounded, filled, Apache-2.0).\n\n"
              "/// Icon key -> Material Symbols name.\n"
              "pub const ICONS: &[(&str, &str)] = &[\n")
    for key, name in icons.items():
        out.write(f'    ("{key}", "{name}"),\n')
    out.write("];\n\n/// Colour key -> (seed, tile): the tile is one of the launcher's six tones (design 34 P1).\n"
              "pub const COLORS: &[(&str, &str, &str)] = &[\n")
    for key, c in colors.items():
        out.write(f'    ("{key}", "{c["seed"]}", "{c["tile"]}"),\n')
    out.write("];\n")

with open("server/src/music_icons.rs", "w") as out:
    out.write("//! Generated by scripts/material-symbols.sh from contracts/music/music_icons.json - don't edit. The\n"
              "//! parent's icon and colour choices for a music category (design 21); the glyphs are\n"
              "//! `static/music-icons/<key>.svg` (Material Symbols Rounded, filled, Apache-2.0).\n\n"
              "/// Icon key -> Material Symbols name.\n"
              "pub const ICONS: &[(&str, &str)] = &[\n")
    for key, name in music["icons"].items():
        out.write(f'    ("{key}", "{name}"),\n')
    out.write("];\n\n/// Colour key -> the tile colour (white on it >= 3:1).\n"
              "pub const COLORS: &[(&str, &str)] = &[\n")
    for key, color in music["colors"].items():
        out.write(f'    ("{key}", "{color}"),\n')
    out.write("];\n")

# The music app (design 21 step 2): the same glyphs as Android vectors, and its table.
os.makedirs("music/app/src/main/res/drawable", exist_ok=True)
os.makedirs("music/app/src/main/assets/licenses", exist_ok=True)
os.makedirs("music/app/src/test/resources", exist_ok=True)
for key, name in music["icons"].items():
    with open(f"music/app/src/main/res/drawable/music_glyph_{key}.xml", "w") as out:
        out.write('<?xml version="1.0" encoding="utf-8"?>\n'
                  f"<!-- {note_for(name)} (assets/licenses/Apache-2.0.txt).\n"
                  "     Changed: SVG to an Android vector, white fill. Generated by scripts/material-symbols.sh. -->\n"
                  '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                  '    android:width="24dp"\n    android:height="24dp"\n'
                  '    android:viewportWidth="960"\n    android:viewportHeight="960">\n'
                  '    <group android:translateY="960">\n'
                  f'        <path\n            android:fillColor="#FFFFFFFF"\n            android:pathData="{glyph_path(name)}" />\n'
                  "    </group>\n</vector>\n")
shutil.copy(os.path.join(work, "LICENSE"), "music/app/src/main/assets/licenses/Apache-2.0.txt")
# The music player (design 50): "15 s tilbake", "30 s fram" (the numbers are drawn over them) and the favourite heart.
PLAYER_GLYPHS = {"replay": "replay", "forward_media": "forward_media", "favorite": "favorite"}
for key, name in PLAYER_GLYPHS.items():
    with open(f"music/app/src/main/res/drawable/player_glyph_{key}.xml", "w") as out:
        out.write('<?xml version="1.0" encoding="utf-8"?>\n'
                  f"<!-- {note_for(name)} (assets/licenses/Apache-2.0.txt).\n"
                  "     Changed: SVG to an Android vector, white fill. Generated by scripts/material-symbols.sh. -->\n"
                  '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
                  '    android:width="24dp"\n    android:height="24dp"\n'
                  '    android:viewportWidth="960"\n    android:viewportHeight="960">\n'
                  '    <group android:translateY="960">\n'
                  f'        <path\n            android:fillColor="#FFFFFFFF"\n            android:pathData="{glyph_path(name)}" />\n'
                  "    </group>\n</vector>\n")
with open("music/app/src/main/java/me/vibb/music/ui/MusicGlyphs.kt", "w") as out:
    out.write("// Generated by scripts/material-symbols.sh from contracts/music/music_icons.json - don't edit.\n"
              "package me.vibb.music.ui\n\n"
              "import me.vibb.music.R\n\n"
              "/**\n * The parent's icon and colour choices for a music category (design 21): Material Symbols Rounded,\n"
              " * filled (Apache-2.0, `res/drawable/music_glyph_*.xml`), and the tile colours. `MusicGlyphsTest`\n"
              " * checks them against `music_icons.json`.\n */\n"
              "object MusicGlyphs {\n"
              "    /** Icon key -> its white glyph. */\n"
              "    val ICONS: Map<String, Int> = linkedMapOf(\n")
    for key in music["icons"]:
        out.write(f'        "{key}" to R.drawable.music_glyph_{key},\n')
    out.write("    )\n\n    /** Colour key -> the tile colour (ARGB). */\n"
              "    val COLORS: Map<String, Int> = linkedMapOf(\n")
    for key, color in music["colors"].items():
        out.write(f'        "{key}" to {argb(color)}.toInt(),\n')
    out.write("    )\n}\n")
PY
echo "Done: $(python3 -c 'import json; print(len(json.load(open("contracts/core/app_icons.json"))["icons"]))') app icons, $(python3 -c 'import json; print(len(json.load(open("contracts/music/music_icons.json"))["icons"]))') music icons."
