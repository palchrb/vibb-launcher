#!/usr/bin/env python3
# fake-storytel.py - a fake Storytel for the music app on the emulator (design 26b §4.6, step 3;
# docs/testing/emulator.md §6i) and for the server's chain under STORYTEL_BASE (design 58 §2.6, §6i B).
#
# Part of handy (palchrb/vibb-launcher), licensed under the GNU General Public License v3.0 or later
# (LICENSE). Modelled on palchrb/vibb's test fakes and its rule that both fakes answer from ONE source
# of truth (tests/sonos_contract.py; MIT License, Copyright (c) 2026 palchrb; see NOTICE.md), and on
# scripts/fake-sonos.py. Python 3, stdlib only; run it with `python3 -I`.
"""A fake Storytel: the login, the bookshelf, the asset call's 302, a CDN serving silent WAV books, and the
server's session route for the phone alone (/fake/jwt).

    python3 -I scripts/fake-storytel.py                          # port 8730, books 111:20,222:5,333:5 (MB)
    python3 -I scripts/fake-storytel.py --drop-at 40 --token-ttl 30
    python3 -I scripts/fake-storytel.py --locked 222
    python3 -I scripts/fake-storytel.py --refuse
    python3 -I scripts/fake-storytel.py --login-5xx              # design 58: a login outage (Q-B)
    python3 -I scripts/fake-storytel.py --revoke-after 1         # design 58: the JWT revoked after the first book
    python3 -I scripts/fake-storytel.py --jwt-ttl 120            # design 58: /fake/jwt's life (the room's prefetch)
    python3 -I scripts/fake-storytel.py --jwt-down | --off | --busy 30
    python3 -I scripts/fake-storytel.py --slow-mint 5 --no-download 222,333   # design 26b step 4b, with fake-sonos.py
    python3 -I scripts/fake-storytel.py --single-use             # design 158: a CDN token answers one request
    python3 -I scripts/fake-storytel.py --store-claim            # design 158: the login's JWT holds a store claim
    python3 -I scripts/fake-storytel.py --print-listing 5 > debug-feed/items/5.json
    python3 -I scripts/fake-storytel.py --selftest

Every answer comes from fixtures the tests read. The login is in server/testdata/storytel/ -
fake_login_request.json, fake_login_answers.json, aes_vectors.json, read by the server's
fake_login_fixtures_match - and the bookshelf is the server's bookshelf.json: only the server's chain (§6i B)
logs in, the phone never does (design 58). The login is accepted only for fake_login_request.json's email and
`pwd` hex (stdlib Python has no AES, so the hex is compared as the fixture spells it; aes_vectors.json pins
it), answered with fake_login_answers.json's `ok` (or `no_jwt`) body, its jwt the current FAKE-JWT-<n>.
/fake/jwt answers the server route's bodies from contracts/music/storytel_token_answers.json (the launcher's
and the music app's tests read the same rows): the phone alone on §6i A asks it instead of the launcher. The
asset call answers asset_302.json's status with a Location shaped like the fixture's (`consumableId` and
`token` in the query) and asset_locked.json's status for a locked book (both in the music app's resources).
Every value is fake (FAKE-JWT-<n>, sessions 1:<16 hex>, FAKE-SIG-<n>, k@example.invalid): nothing here may
look like a real account.

    GET /api/login.action?m=1&uid=<email>&pwd=<hex>   200 + {"accountInfo": {"jwt": "FAKE-JWT-<n>"}};
                                                       --refuse (or another login): 403; --no-jwt: 200 without one;
                                                       --login-5xx: 503; after a revoke it issues FAKE-JWT-<n+1>
    GET /fake/jwt[?stale=<session>]                    the route's `ok` row: the current FAKE-JWT-<n>, expires_in_s
                                                       its life left of --jwt-ttl (3540), session 1:<n in 16 hex>; as
                                                       the server, a plain ask below min(900, ttl / 2) left and a
                                                       stale naming the current session issue FAKE-JWT-<n+1>;
                                                       --refuse: `refused` 409, --off: `off` 404, --busy S: `busy`
                                                       429 with S, --jwt-down: `unreachable` 502
    POST /libraries/bookshelf                          the current JWT checked (401 otherwise); bookshelf.json
    GET /explore/lists/series/<id>[?...&nextPageToken=10]
                                                       design 158's whole series: no Authorization needed (one given
                                                       must be the current JWT, else 401; an Accept other than
                                                       explore-v21 406); series 4242 answers the
                                                       server's series_page1.json, with nextPageToken=10 its
                                                       series_page2.json; any other series 404
    GET /assets/v2/consumables/<cid>/abook            the current JWT checked (401 without it or another one;
                                                       --revoke-after K: after the K-th accepted call the JWT is
                                                       revoked - 401 - until a login or a stale /fake/jwt issues
                                                       the next); 302 to
                                                       http://<advertise>:<port>/cdn/<cid>.wav?consumableId=<cid>&token=FAKE-SIG-<n>
                                                       (--slow-mint S: after S seconds); a --locked cid: 403, no Location
    GET /cdn/<cid>.wav                                 a silent WAV of --books cid:MB; Range (206, 416 past the end);
                                                       the token valid --token-ttl seconds after its mint, then 403;
                                                       --drop-at P closes each book's first transfer at P %;
                                                       --single-use: a token answers one request, then 403 (design
                                                       158: a streamed seek's reused URL refused, a fresh mint heals);
                                                       a --no-download cid: 503 (it mints, but never reaches the
                                                       phone: a book not downloaded that a Sonos room still plays -
                                                       the fake speaker never fetches; step 4b's checks)

The log shows every request with its Range and token (fake values), so a resumed book reads as
"Range bytes=N- token=FAKE-SIG-2" after "dropped at 40 %"; every /fake/jwt ask is one line starting `jwt`.
"""

import argparse
import base64
import http.client
import json
import math
import os
import re
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
# The asset call's fixtures (the music app reads them).
FIXTURES = os.path.join(HERE, "..", "music", "app", "src", "test", "resources", "storytel")
# The login's and the bookshelf's (design 58 step 1: the server reads them; fake_login_fixtures_match).
SERVER_FIXTURES = os.path.join(HERE, "..", "server", "testdata", "storytel")
# The session route's answers (design 58 §8: the server, the launcher and the music app read the same rows).
TOKEN_ANSWERS = os.path.join(HERE, "..", "contracts", "music", "storytel_token_answers.json")
T0 = time.monotonic()
RATE = 22050          # Hz, 16-bit mono: 44 100 bytes a second of silence
HEADER = 44
CID = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


def log(msg):
    print(f"[{time.monotonic() - T0:7.1f}] {msg}", flush=True)


def fixture(name, where=FIXTURES):
    with open(os.path.join(where, name), encoding="utf-8") as f:
        return json.load(f)


def server_fixture(name):
    return fixture(name, SERVER_FIXTURES)


def wav_header(size):
    """The 44-byte RIFF header of a silent 16-bit mono PCM file of `size` bytes in all."""
    data = size - HEADER
    return (b"RIFF" + (size - 8).to_bytes(4, "little") + b"WAVEfmt " + (16).to_bytes(4, "little")
            + (1).to_bytes(2, "little") + (1).to_bytes(2, "little") + RATE.to_bytes(4, "little")
            + (RATE * 2).to_bytes(4, "little") + (2).to_bytes(2, "little") + (16).to_bytes(2, "little")
            + b"data" + data.to_bytes(4, "little"))


def duration_ms(size):
    return (size - HEADER) * 1000 // (RATE * 2)


class Storytel:
    """The fake's state: the fixtures, the books, the minted tokens."""

    def __init__(self, args):
        self.request = server_fixture("fake_login_request.json")
        answers = server_fixture("fake_login_answers.json")
        self.ok, self.no_jwt_answer = answers["ok"], answers["no_jwt"]
        with open(os.path.join(SERVER_FIXTURES, "bookshelf.json"), "rb") as f:
            self.shelf = f.read()
        self.series = {}          # (series id, page token or None) -> the page's bytes (design 158)
        for token, name in ((None, "series_page1.json"), ("10", "series_page2.json")):
            with open(os.path.join(SERVER_FIXTURES, name), "rb") as f:
                self.series[("4242", token)] = f.read()
        self.single_use = getattr(args, "single_use", False)
        self.store_claim = getattr(args, "store_claim", False)
        self.used = set()         # tokens a --single-use CDN has answered
        self.asset = fixture("asset_302.json")
        self.locked_answer = fixture("asset_locked.json")
        first = self.ok["body"]["accountInfo"]["jwt"]
        assert first == "FAKE-JWT-1", first
        self.jwt_n = 1            # the current JWT is FAKE-JWT-<jwt_n>
        self.issued = time.monotonic()   # when it was issued: /fake/jwt answers its life left, as the server does
        self.revoked = False      # the current JWT answers 401 until a login issues the next
        self.revoke_after = getattr(args, "revoke_after", 0) or 0
        self.accepted = 0         # asset calls accepted with the current JWT so far
        self.login_5xx = getattr(args, "login_5xx", False)
        with open(TOKEN_ANSWERS, encoding="utf-8") as f:
            self.token_rows = {row["name"]: row for row in json.load(f)["answers"]}
        self.jwt_ttl = getattr(args, "jwt_ttl", 3540)
        self.off, self.busy = getattr(args, "off", False), getattr(args, "busy", 0)
        self.jwt_down = getattr(args, "jwt_down", False)
        self.books = {}
        for part in filter(None, (args.books or "").split(",")):
            cid, _, mb = part.partition(":")
            if not CID.match(cid):
                raise SystemExit(f"--books: {cid!r} is not a consumable id")
            self.books[cid] = HEADER + int(float(mb or "1") * 1_000_000) // 2 * 2
        self.locked = set(filter(None, (args.locked or "").split(",")))
        self.no_download = set(filter(None, (getattr(args, "no_download", "") or "").split(",")))
        self.refuse, self.no_jwt = args.refuse, args.no_jwt
        self.token_ttl, self.drop_at, self.slow_mint = args.token_ttl, args.drop_at, args.slow_mint
        self.advertise, self.port = args.advertise, args.port
        self.lock = threading.Lock()
        self.minted = {}        # token -> (cid, monotonic at mint)
        self.serial = 0
        self.dropped = set()    # books whose first transfer was cut already
        self.logins = 0

    @property
    def jwt(self):
        """FAKE-JWT-<n>; with --store-claim a payload holding the store claim (design 158 D3: the series list goes
        without a bearer), its JSON opened with a space so the token never starts a real JWT's `eyJ`."""
        if not self.store_claim:
            return f"FAKE-JWT-{self.jwt_n}"
        payload = base64.urlsafe_b64encode(b'{ "store": "FAKE-NO" }').rstrip(b"=").decode()
        return f"FAKE-JWT-{self.jwt_n}.{payload}.FAKE-SIG"

    def next_jwt(self, why):
        """Issue FAKE-JWT-<n+1>: a login after a revoke, a stale ask, or a renewal (under the lock)."""
        self.jwt_n += 1
        self.revoked, self.accepted = False, 0
        self.issued = time.monotonic()
        log(f"jwt #{self.jwt_n} ({why})")

    @property
    def session(self):
        """The current JWT's session, as the server names one: the debug generation 1 and 16 hex."""
        return f"1:{self.jwt_n:016x}"

    def bearer_ok(self, header):
        """The request's bearer is the current JWT and it isn't revoked."""
        return header == f"Bearer {self.jwt}" and not self.revoked

    def location(self, cid):
        """A CDN URL shaped like asset_302.json's Location: the same query names, our host."""
        names = list(urllib.parse.parse_qs(urllib.parse.urlsplit(self.asset["location"]).query))
        assert names == ["consumableId", "token"], names
        with self.lock:
            self.serial += 1
            token = f"FAKE-SIG-{self.serial}"
            self.minted[token] = (cid, time.monotonic())
        query = urllib.parse.urlencode({"consumableId": cid, "token": token})
        return f"http://{self.advertise}:{self.port}/cdn/{cid}.wav?{query}", token

    def listing(self, entry, version):
        """A listing document (design 26b §2.4: one item per book, url null) for the debug feed."""
        return {"v": 1, "entry": entry, "version": version, "items": [
            {"key": cid, "title": f"Bok {i + 1}", "url": None, "hls": False, "duration_ms": duration_ms(size), "art": None}
            for i, (cid, size) in enumerate(self.books.items())]}


def handler_for(st):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def send(self, status, body=b"", headers=()):
            self.send_response(status)
            for k, v in headers:
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def do_GET(self):
            url = urllib.parse.urlsplit(self.path)
            query = urllib.parse.parse_qs(url.query)
            m = re.match(r"^/assets/v2/consumables/([^/]+)/abook$", url.path)
            c = re.match(r"^/cdn/([^/]+)\.wav$", url.path)
            if url.path == "/api/login.action":
                return self.login(query)
            if url.path == "/libraries/bookshelf":
                return self.send(405)
            if url.path == "/fake/jwt":
                return self.fake_jwt(query.get("stale", [None])[0])
            s = re.match(r"^/explore/lists/series/([^/]+)$", url.path)
            if s:
                return self.series(s.group(1), query.get("nextPageToken", [None])[0])
            if m:
                return self.mint(m.group(1))
            if c:
                return self.cdn(c.group(1), query)
            log(f"GET {url.path}: 404")
            self.send(404)

        def do_POST(self):
            url = urllib.parse.urlsplit(self.path)
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(min(length, 65536))
            if url.path != "/libraries/bookshelf":
                log(f"POST {url.path}: 404")
                return self.send(404)
            if not st.bearer_ok(self.headers.get("Authorization")):
                log(f"bookshelf: 401 ({'revoked' if st.revoked else 'no bearer or another one'})")
                return self.send(401)
            log(f"bookshelf: 200 ({len(st.shelf)} bytes)")
            self.send(200, st.shelf, [("Content-Type", "application/json")])

        def login(self, query):
            st.logins += 1
            who = query.get("uid", [""])[0]
            known = who == st.request["email"] and query.get("pwd", [""])[0] == st.request["pwd"] \
                and query.get("m", [""])[0] == "1"
            if st.refuse or not known:
                log(f"login #{st.logins}: 403 ({'--refuse' if st.refuse else 'not the fixture login'})")
                return self.send(403, b'{"error":"refused"}', [("Content-Type", "application/json")])
            if st.login_5xx:
                log(f"login #{st.logins}: 503 (--login-5xx)")
                return self.send(503, b'{"error":"unavailable"}', [("Content-Type", "application/json")])
            if st.no_jwt:
                log(f"login #{st.logins}: {st.no_jwt_answer['status']} without a jwt")
                return self.send(st.no_jwt_answer["status"], json.dumps(st.no_jwt_answer["body"]).encode(),
                                 [("Content-Type", "application/json")])
            with st.lock:
                if st.revoked:
                    st.next_jwt("a login after the revoke")
                jwt = st.jwt
            body = json.loads(json.dumps(st.ok["body"]))
            body["accountInfo"]["jwt"] = jwt
            log(f"login #{st.logins}: {st.ok['status']} jwt #{st.jwt_n}")
            self.send(st.ok["status"], json.dumps(body).encode(), [("Content-Type", "application/json")])

        def series(self, sid, token):
            """Design 158 §3: Storytel's series list, a page at a time (the server's fixtures)."""
            given = self.headers.get("Authorization")
            if given is not None and not st.bearer_ok(given):
                log(f"series {sid}: 401 (a bearer that isn't the current JWT)")
                return self.send(401)
            if self.headers.get("Accept") != "application/vnd.storytel.explore-v21+json":
                log(f"series {sid}: 406 (Accept {self.headers.get('Accept')!r}, not v21)")
                return self.send(406)
            page = st.series.get((sid, token))
            if page is None:
                log(f"series {sid} token={token or '-'}: 404")
                return self.send(404)
            log(f"series {sid} token={token or '-'}: 200 ({'bearer' if given else 'no bearer'})")
            self.send(200, page, [("Content-Type", "application/json")])

        def fake_jwt(self, stale):
            """The server's session route for the phone alone (design 58 §5.6), from the shared answers' rows."""
            def answer(name, **values):
                row = st.token_rows[name]
                body = dict(row["body"], **values)
                self.send(row["http"], json.dumps(body).encode(), [("Content-Type", "application/json")])
            if st.off:
                log("jwt: off (--off)")
                return answer("off")
            if st.refuse:
                log("jwt: refused (--refuse)")
                return answer("refused")
            if st.busy:
                log(f"jwt: busy {st.busy} s (--busy)")
                return answer("busy", retry_after_s=st.busy)
            if st.jwt_down:
                log("jwt: unreachable (--jwt-down)")
                return answer("unreachable")
            with st.lock:
                # the server's rules (design 58 §2.1): its JWT ages, and a plain ask below min(15 min, life / 2)
                # left gets a new one (PHONE_MIN_LEFT; qa-58-step2-code S2-1); a force naming it gets the next
                left = st.jwt_ttl - (time.monotonic() - st.issued)
                if stale is not None and stale == st.session:
                    st.next_jwt(f"stale {stale}")
                elif left < min(900, st.jwt_ttl / 2):
                    st.next_jwt("renewed")
                else:
                    log(f"jwt #{st.jwt_n}{' (stale: an older session)' if stale else ''}, expires_in_s {math.ceil(left)}")
                left = st.jwt_ttl - (time.monotonic() - st.issued)
                jwt, session = st.jwt, st.session
            answer("ok", jwt=jwt, expires_in_s=max(1, math.ceil(left)), session=session)

        def mint(self, cid):
            if not st.bearer_ok(self.headers.get("Authorization")):
                log(f"asset {cid}: 401 ({'revoked' if st.revoked else 'no bearer or another one'})")
                return self.send(401)
            if cid in st.locked or cid not in st.books:
                status = st.locked_answer["status"]
                log(f"asset {cid}: {status} ({'locked' if cid in st.locked else 'no such book'}), no Location")
                return self.send(status)
            if st.slow_mint:
                time.sleep(st.slow_mint)
            location, token = st.location(cid)
            with st.lock:
                st.accepted += 1
                if st.revoke_after and st.accepted >= st.revoke_after:
                    st.revoked = True
                    log(f"jwt #{st.jwt_n} revoked after asset call #{st.accepted} (--revoke-after)")
            log(f"asset {cid}: {st.asset['status']} -> /cdn/{cid}.wav token={token}")
            self.send(st.asset["status"], headers=[("Location", location)])

        def cdn(self, cid, query):
            token = query.get("token", [""])[0]
            rng = self.headers.get("Range")
            with st.lock:
                minted = st.minted.get(token)
            if cid not in st.books:
                log(f"cdn {cid}: 404")
                return self.send(404)
            if minted is None or minted[0] != cid:
                log(f"cdn {cid}: 403 (token={token or '-'} unknown)")
                return self.send(403)
            if st.token_ttl and time.monotonic() - minted[1] > st.token_ttl:
                log(f"cdn {cid}: 403 (token={token} expired)")
                return self.send(403)
            if st.single_use:
                with st.lock:
                    used = token in st.used
                    st.used.add(token)
                if used:
                    log(f"cdn {cid}: 403 (token={token} used once already, --single-use)")
                    return self.send(403)
            if cid in st.no_download:
                log(f"cdn {cid}: 503 (--no-download: this book stays off the phone)")
                return self.send(503)
            size = st.books[cid]
            start, end, status = 0, size - 1, 200
            if rng:
                r = re.match(r"^bytes=(\d+)-(\d*)$", rng.strip())
                if not r:
                    return self.send(416, headers=[("Content-Range", f"bytes */{size}")])
                start = int(r.group(1))
                end = min(int(r.group(2)), size - 1) if r.group(2) else size - 1
                if start >= size or start > end:
                    log(f"cdn {cid}: 416 (Range {rng}, {size} bytes)")
                    return self.send(416, headers=[("Content-Range", f"bytes */{size}")])
                status = 206
            log(f"cdn {cid}: {status} Range {rng or '-'} token={token} ({end - start + 1} bytes)")
            self.send_response(status)
            self.send_header("Content-Type", "audio/wav")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            cut = None
            with st.lock:
                if st.drop_at and cid not in st.dropped:
                    st.dropped.add(cid)
                    cut = size * st.drop_at // 100
            header = wav_header(size)
            pos = start
            zeros = bytes(1 << 16)
            try:
                while pos <= end:
                    if cut is not None and pos >= cut:
                        log(f"cdn {cid}: dropped at {st.drop_at} % ({pos} bytes)")
                        self.close_connection = True
                        self.connection.shutdown(2)
                        return
                    stop = min(end + 1, pos + len(zeros), cut if cut is not None and cut > pos else end + 1)
                    if pos < HEADER:
                        chunk = header[pos:min(stop, HEADER)]
                    else:
                        chunk = zeros[:stop - pos]
                    self.wfile.write(chunk)
                    pos += len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                log(f"cdn {cid}: the client went away at {pos} bytes")
                self.close_connection = True

    return Handler


def serve(st, bind):
    srv = ThreadingHTTPServer((bind, st.port), handler_for(st))
    st.port = srv.server_address[1]   # port 0 -> the one the system chose (the selftest)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


# --- the selftest ---------------------------------------------------------------------------------

def selftest():
    # 1. The fixtures the tests read hold what this fake answers from, and agree with each other.
    request, answers = server_fixture("fake_login_request.json"), server_fixture("fake_login_answers.json")
    ok, no_jwt = answers["ok"], answers["no_jwt"]
    asset, locked, vectors = fixture("asset_302.json"), fixture("asset_locked.json"), server_fixture("aes_vectors.json")
    with open(TOKEN_ANSWERS, encoding="utf-8") as f:
        rows = {row["name"]: row for row in json.load(f)["answers"]}
    assert {"ok", "off", "refused", "busy", "unreachable"} <= set(rows), rows
    assert rows["ok"]["body"]["jwt"].startswith("FAKE-JWT-") and rows["refused"]["http"] == 409, rows
    # design 58 step 2: the phone logs in no more - no login fixture of its own is left
    assert sorted(os.listdir(FIXTURES)) == ["asset_302.json", "asset_locked.json"], os.listdir(FIXTURES)
    shelf = server_fixture("bookshelf.json")
    assert isinstance(shelf.get("items"), dict) and shelf["items"], "the bookshelf has books"
    assert request["query"] == urllib.parse.urlencode({"m": "1", "uid": request["email"], "pwd": request["pwd"]}), request
    assert {"password": request["password"], "hex": request["pwd"]} in vectors["vectors"], "the pwd is an AES vector"
    assert ok["status"] == 200 and ok["body"]["accountInfo"]["jwt"].startswith("FAKE-JWT-")
    assert no_jwt["status"] == 200 and "jwt" not in no_jwt["body"]["accountInfo"]
    assert 300 <= asset["status"] < 400 and urllib.parse.parse_qs(urllib.parse.urlsplit(asset["location"]).query)["token"][0].startswith("FAKE-SIG-")
    assert locked["status"] == 403 and locked["location"] is None
    names = [os.path.join(FIXTURES, n) for n in os.listdir(FIXTURES)] + \
        [os.path.join(SERVER_FIXTURES, n) for n in os.listdir(SERVER_FIXTURES)] + [TOKEN_ANSWERS]
    for path in names:
        text = open(path, encoding="utf-8").read()
        assert "eyJ" not in text and "@" not in text.replace("k@example.invalid", "").replace("%40", ""), path
    print(f"1. {len(names)} fixtures parse, agree with each other and hold fake values only OK")

    def start(**over):
        ns = argparse.Namespace(books="111:0.2,222:0.05,333:0.05", locked="", refuse=False, no_jwt=False, token_ttl=0.0,
                                drop_at=0, slow_mint=0.0, advertise="127.0.0.1", port=0, no_download="",
                                login_5xx=False, revoke_after=0, jwt_ttl=3540, off=False, busy=0, jwt_down=False,
                                single_use=False, store_claim=False)
        for k, v in over.items():
            setattr(ns, k, v)
        st = Storytel(ns)
        return st, serve(st, "127.0.0.1")

    def get(st, path, headers=None, method="GET", body=None):
        conn = http.client.HTTPConnection("127.0.0.1", st.port, timeout=10)
        conn.request(method, path, body=body, headers=headers or {})
        r = conn.getresponse()        # http.client never follows a redirect: the 302 is ours
        body = r.read()
        conn.close()
        return r.status, dict(r.getheaders()), body

    bearer = {"Authorization": f"Bearer {ok['body']['accountInfo']['jwt']}"}
    st, srv = start()
    try:
        # 2. the login: the fixture's exact query, anything else refused
        status, _, body = get(st, "/api/login.action?" + request["query"])
        assert status == 200 and json.loads(body)["accountInfo"]["jwt"] == "FAKE-JWT-1", (status, body)
        wrong = urllib.parse.urlencode({"m": "1", "uid": request["email"], "pwd": vectors["vectors"][1]["hex"]})
        assert get(st, "/api/login.action?" + wrong)[0] == 403
        print("2. the login answers the fixture's login only OK")

        # 3. the asset call: the bearer checked, the 302 captured with the fixture's query shape, a locked book 403
        assert get(st, "/assets/v2/consumables/111/abook")[0] == 401
        status, headers, _ = get(st, "/assets/v2/consumables/111/abook", bearer)
        assert status == asset["status"], status
        loc = urllib.parse.urlsplit(headers["Location"])
        q = urllib.parse.parse_qs(loc.query)
        assert loc.path == "/cdn/111.wav" and q["consumableId"] == ["111"] and q["token"] == ["FAKE-SIG-1"], headers
        assert get(st, "/assets/v2/consumables/999/abook", bearer)[0] == locked["status"]
        print("3. the asset call: bearer, 302 with consumableId and a fake token, unknown book 403 OK")

        # 4. the CDN: the whole book, a WAV of the given size; Range resumes; past the end 416; a stranger's token 403
        cdn = f"{loc.path}?{loc.query}"
        status, headers, body = get(st, cdn)
        size = st.books["111"]
        assert status == 200 and len(body) == size and body[:4] == b"RIFF" and body[8:12] == b"WAVE", (status, len(body))
        assert body[HEADER:] == bytes(size - HEADER), "silence"
        status, headers, part = get(st, cdn, {"Range": "bytes=1000-"})
        assert status == 206 and part == body[1000:] and headers["Content-Range"] == f"bytes 1000-{size - 1}/{size}", headers
        assert get(st, cdn, {"Range": f"bytes={size}-"})[0] == 416
        assert get(st, "/cdn/222.wav?consumableId=222&token=FAKE-SIG-1")[0] == 403, "a token is for its book"
        assert get(st, "/cdn/111.wav?consumableId=111&token=FAKE-SIG-99")[0] == 403
        listing = st.listing(5, "00ff00ff00ff00ff")
        assert [i["key"] for i in listing["items"]] == ["111", "222", "333"] and all(i["url"] is None for i in listing["items"])
        assert listing["items"][0]["duration_ms"] == duration_ms(size)
        print("4. the CDN: a silent WAV, Range 206, 416 past the end, tokens per book; the listing OK")
    finally:
        srv.shutdown()

    # 5. --token-ttl, --drop-at, --slow-mint, --refuse, --no-jwt
    st, srv = start(token_ttl=0.3, drop_at=40, slow_mint=0.3)
    try:
        t0 = time.monotonic()
        loc = urllib.parse.urlsplit(get(st, "/assets/v2/consumables/111/abook", bearer)[1]["Location"])
        assert time.monotonic() - t0 >= 0.3, "--slow-mint"
        cdn = f"{loc.path}?{loc.query}"
        size = st.books["111"]
        conn = http.client.HTTPConnection("127.0.0.1", st.port, timeout=10)
        conn.request("GET", cdn)
        r = conn.getresponse()
        got = b""
        try:
            got = r.read()
        except http.client.IncompleteRead as e:
            got = e.partial
        conn.close()
        assert len(got) == size * 40 // 100, (len(got), size)
        status, _, rest = get(st, cdn, {"Range": f"bytes={len(got)}-"})
        assert status == 206 and len(got) + len(rest) == size, "the second transfer runs to the end"
        time.sleep(0.4)
        assert get(st, cdn, {"Range": f"bytes={len(got)}-"})[0] == 403, "the token expired"
        fresh = urllib.parse.urlsplit(get(st, "/assets/v2/consumables/111/abook", bearer)[1]["Location"])
        assert get(st, f"{fresh.path}?{fresh.query}", {"Range": f"bytes={len(got)}-"})[0] == 206, "a fresh mint resumes"
        print("5a. --slow-mint, --drop-at 40 (the first transfer cut, Range resumes), --token-ttl (403, a re-mint heals) OK")
    finally:
        srv.shutdown()
    for flag, want in (("refuse", 403), ("no_jwt", 200)):
        st, srv = start(**{flag: True})
        try:
            status, _, body = get(st, "/api/login.action?" + request["query"])
            assert status == want and b"FAKE-JWT" not in body, (flag, status, body)
        finally:
            srv.shutdown()
    st, srv = start(locked="222")
    try:
        assert get(st, "/assets/v2/consumables/222/abook", bearer)[0] == locked["status"]
        assert get(st, "/assets/v2/consumables/111/abook", bearer)[0] == asset["status"]
    finally:
        srv.shutdown()
    print("5b. --refuse 403, --no-jwt 200 without a jwt, --locked 222 403 while 111 mints OK")
    st, srv = start(no_download="222")
    try:
        status, headers, _ = get(st, "/assets/v2/consumables/222/abook", bearer)
        assert status == asset["status"], "a book kept off the phone still mints (a room plays it)"
        loc = urllib.parse.urlsplit(headers["Location"])
        assert urllib.parse.parse_qs(loc.query)["consumableId"] == ["222"]
        assert get(st, f"{loc.path}?{loc.query}")[0] == 503, "but never downloads"
        loc = urllib.parse.urlsplit(get(st, "/assets/v2/consumables/111/abook", bearer)[1]["Location"])
        assert get(st, f"{loc.path}?{loc.query}")[0] == 200
    finally:
        srv.shutdown()
    print("5c. --no-download 222: it mints (for a Sonos room) but the CDN answers 503, while 111 downloads OK")

    # 6. design 58: the bookshelf (the server's chain), --login-5xx, --revoke-after
    st, srv = start()
    try:
        form = {"Content-Type": "application/x-www-form-urlencoded"}
        status, _, body = get(st, "/libraries/bookshelf", dict(bearer, **form), "POST", b'{"items":[]}')
        assert status == 200 and json.loads(body) == shelf, status
        assert get(st, "/libraries/bookshelf", form, "POST", b'{"items":[]}')[0] == 401
        assert get(st, "/libraries/bookshelf", {"Authorization": "Bearer FAKE-JWT-9"}, "POST", b"{}")[0] == 401
        assert get(st, "/libraries/bookshelf")[0] == 405
    finally:
        srv.shutdown()
    st, srv = start(login_5xx=True)
    try:
        status, _, body = get(st, "/api/login.action?" + request["query"])
        assert status == 503 and b"FAKE-JWT" not in body, (status, body)
    finally:
        srv.shutdown()
    st, srv = start(revoke_after=1)
    try:
        assert get(st, "/assets/v2/consumables/111/abook", bearer)[0] == asset["status"], "the first book"
        assert get(st, "/assets/v2/consumables/222/abook", bearer)[0] == 401, "revoked: the second book"
        assert get(st, "/libraries/bookshelf", bearer, "POST", b"{}")[0] == 401
        status, _, body = get(st, "/api/login.action?" + request["query"])
        assert status == 200 and json.loads(body)["accountInfo"]["jwt"] == "FAKE-JWT-2", body
        second = {"Authorization": "Bearer FAKE-JWT-2"}
        assert get(st, "/assets/v2/consumables/222/abook", bearer)[0] == 401, "the old JWT stays refused"
        assert get(st, "/assets/v2/consumables/222/abook", second)[0] == asset["status"]
        status, _, body = get(st, "/api/login.action?" + request["query"])
        assert json.loads(body)["accountInfo"]["jwt"] == "FAKE-JWT-3", "revoked again after one call"
    finally:
        srv.shutdown()
    print("6. design 58: the bookshelf behind the JWT, --login-5xx 503, --revoke-after 1 (401, then FAKE-JWT-2) OK")

    # 7. design 58 step 2: /fake/jwt - the route's rows, --jwt-ttl, the waits, a stale ask after a revoke
    def jwt(st, stale=None):
        status, _, body = get(st, "/fake/jwt" + (f"?stale={stale}" if stale else ""))
        return status, json.loads(body)

    st, srv = start(revoke_after=1, jwt_ttl=120)
    try:
        status, body = jwt(st)
        assert status == rows["ok"]["http"] and body.keys() == rows["ok"]["body"].keys(), (status, body)
        assert body == {"status": "ok", "jwt": "FAKE-JWT-1", "expires_in_s": 120, "session": "1:0000000000000001"}, body
        assert jwt(st)[1]["jwt"] == "FAKE-JWT-1", "a plain ask: the same JWT"
        assert get(st, "/assets/v2/consumables/111/abook", bearer)[0] == asset["status"]
        assert get(st, "/assets/v2/consumables/222/abook", bearer)[0] == 401, "revoked: the second book"
        assert jwt(st)[1]["jwt"] == "FAKE-JWT-1", "a plain ask still gets the kept one"
        assert jwt(st, "1:0000000000000009")[1]["jwt"] == "FAKE-JWT-1", "a stale naming another session"
        status, body = jwt(st, "1:0000000000000001")
        assert body == {"status": "ok", "jwt": "FAKE-JWT-2", "expires_in_s": 120, "session": "1:0000000000000002"}, body
        assert get(st, "/assets/v2/consumables/222/abook", {"Authorization": "Bearer FAKE-JWT-2"})[0] == asset["status"]
    finally:
        srv.shutdown()
    for over, name, extra in (({"refuse": True}, "refused", {}), ({"off": True}, "off", {}),
                              ({"busy": 7}, "busy", {"retry_after_s": 7}), ({"jwt_down": True}, "unreachable", {})):
        st, srv = start(**over)
        try:
            status, body = jwt(st)
            assert status == rows[name]["http"] and body == dict(rows[name]["body"], **extra), (over, status, body)
        finally:
            srv.shutdown()
    st, srv = start(jwt_ttl=2)
    try:
        assert jwt(st)[1]["jwt"] == "FAKE-JWT-1"
        time.sleep(0.5)
        status, body = jwt(st)
        assert body["jwt"] == "FAKE-JWT-1" and body["expires_in_s"] == 2, ("it ages", body)
        time.sleep(0.6)
        status, body = jwt(st)
        assert body["jwt"] == "FAKE-JWT-2" and body["expires_in_s"] == 2, ("below half its life: renewed", body)
    finally:
        srv.shutdown()
    print("7. design 58: /fake/jwt answers the route's rows (--jwt-ttl, --refuse 409, --off 404, --busy 429, "
          "--jwt-down 502), a stale ask after a revoke FAKE-JWT-2, the JWT ages and renews below half its life OK")

    # 8. design 158: the series list (no bearer needed, a wrong one 401, two pages, 404) and --single-use
    st, srv = start(single_use=True)
    try:
        v21 = {"Accept": "application/vnd.storytel.explore-v21+json"}
        base = "/explore/lists/series/4242?includeListDetails=true&includeFormats=abook&kidsMode=false&orderBy=seriesOrder"
        status, _, body = get(st, base + "&store=FAKE-NO", v21)
        first = json.loads(body)
        assert status == 200 and first["nextPageToken"] == "10" and len(first["items"]) == 10, status
        status, _, body = get(st, base + "&nextPageToken=10", dict(v21, **bearer))
        assert status == 200 and json.loads(body)["nextPageToken"] is None, status
        assert get(st, base, dict(v21, Authorization="Bearer FAKE-JWT-9"))[0] == 401
        assert get(st, "/explore/lists/series/26175", v21)[0] == 404
        assert get(st, base, {"Accept": "application/json"})[0] == 406, "only the pinned v21"
        loc = urllib.parse.urlsplit(get(st, "/assets/v2/consumables/111/abook", bearer)[1]["Location"])
        cdn = f"{loc.path}?{loc.query}"
        assert get(st, cdn, {"Range": "bytes=0-99"})[0] == 206
        assert get(st, cdn, {"Range": "bytes=100-"})[0] == 403, "--single-use: the token answered once"
        loc = urllib.parse.urlsplit(get(st, "/assets/v2/consumables/111/abook", bearer)[1]["Location"])
        assert get(st, f"{loc.path}?{loc.query}", {"Range": "bytes=100-"})[0] == 206, "a fresh mint heals"
    finally:
        srv.shutdown()
    st, srv = start(store_claim=True)
    try:
        status, _, body = get(st, "/api/login.action?" + request["query"])
        jwt = json.loads(body)["accountInfo"]["jwt"]
        part = jwt.split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))
        assert status == 200 and jwt.startswith("FAKE-JWT-1.") and claims == {"store": "FAKE-NO"}, jwt
        assert "eyJ" not in jwt, "never a real JWT's shape"
        assert get(st, "/libraries/bookshelf", {"Authorization": f"Bearer {jwt}"}, "POST", b"{}")[0] == 200
    finally:
        srv.shutdown()
    print("8. design 158: the series list's two pages (no bearer needed, a wrong one 401, another series 404), "
          "406 on another Accept, --single-use (a token once, a fresh mint heals), --store-claim OK")
    print("\nFAKE STORYTEL SELFTEST OK - answers built from the same fixtures the JVM tests read.")


def main():
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("--port", type=int, default=8730, help="(default %(default)s)")
    p.add_argument("--bind", default="127.0.0.1",
                   help="address to listen on (default %(default)s: the emulator's 10.0.2.2 is the host's loopback)")
    p.add_argument("--advertise", default="10.0.2.2",
                   help="the host the CDN Locations name, as the emulator sees it (default %(default)s)")
    p.add_argument("--books", default="111:20,222:5,333:5", help="cid:MB,... the series' books in reading order (default %(default)s)")
    p.add_argument("--locked", default="", help="cids whose asset call answers 403 without a Location: 222,333")
    p.add_argument("--refuse", action="store_true", help="refuse every login (403), and /fake/jwt answers `refused` (409)")
    p.add_argument("--no-jwt", action="store_true", help="answer the login 200 without a jwt")
    p.add_argument("--login-5xx", action="store_true", help="answer the login 503 (design 58: an outage, not a refusal)")
    p.add_argument("--revoke-after", type=int, default=0, metavar="K",
                   help="after the K-th accepted asset call the JWT answers 401 until a login or a stale /fake/jwt "
                        "issues the next (design 58: K=1 is the second book)")
    p.add_argument("--jwt-ttl", type=int, default=3540,
                   help="/fake/jwt's JWT life in seconds; it ages and renews below half of it (default %(default)s)")
    p.add_argument("--off", action="store_true", help="/fake/jwt answers `off` (404): Storytel off on the phone")
    p.add_argument("--busy", type=int, default=0, metavar="S", help="/fake/jwt answers `busy` (429) with retry_after_s S")
    p.add_argument("--jwt-down", action="store_true", help="/fake/jwt answers `unreachable` (502): the server's outage")
    p.add_argument("--token-ttl", type=float, default=0.0, help="seconds a minted token is valid (default: forever)")
    p.add_argument("--drop-at", type=int, default=0, help="close each book's first transfer at this percent")
    p.add_argument("--store-claim", action="store_true",
                   help="the login's JWT carries a store claim (design 158 D3: the server reads the series list without a bearer)")
    p.add_argument("--single-use", action="store_true",
                   help="a CDN token answers one request, then 403 (design 158: a stream's reused URL refused)")
    p.add_argument("--slow-mint", type=float, default=0.0, help="seconds before every 302 (step 4b's mint in flight)")
    p.add_argument("--no-download", default="",
                   help="cids the CDN answers 503: minted for a Sonos room, never on the phone (step 4b): 222,333")
    p.add_argument("--print-listing", type=int, metavar="ENTRY",
                   help="print the listing of these books for library entry ENTRY (debug-feed/items/ENTRY.json) and exit")
    p.add_argument("--version", default="00ff00ff00ff00ff",
                   help="the listing's version for --print-listing (default %(default)s: the library snapshot's Storytel entry)")
    p.add_argument("--selftest", action="store_true", help="check the fixtures and the fake against itself, then exit")
    args = p.parse_args()
    if args.selftest:
        selftest()
        return
    st = Storytel(args)
    if args.print_listing is not None:
        print(json.dumps(st.listing(args.print_listing, args.version), indent=2))
        return
    serve(st, args.bind)
    log(f"fake Storytel on {args.bind}:{st.port}, CDN Locations name {args.advertise}:{st.port}; "
        f"books {', '.join(f'{c} ({s // 1_000_000} MB)' for c, s in st.books.items())}")
    log('debug-feed/config.json: {"storytel_base": "http://%s:%d"}' % (args.advertise, st.port))
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
