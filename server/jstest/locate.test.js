// Behaviour of static/locate.js (design 44; the trail chip, 2026-11-24): the Locate map's trail and
// its chip, the Locations page's span pick, the Locations rows. Run: node --test jstest/locate.test.js
"use strict";
const test = require("node:test");
const assert = require("node:assert");
const { install, bubble, trailColour } = require("../static/locate.js");

/** A fake Leaflet that records what was drawn. */
function fakeLeaflet() {
    const calls = [];
    const layer = () => ({
        addTo(target) { calls.push(["addTo", this.kind]); this.target = target; return this; },
    });
    const map = {
        zoom: 0,
        setView: (at, zoom) => { calls.push(["setView", at, zoom]); map.zoom = zoom; return map; },
        fitBounds: (all) => calls.push(["fitBounds", all.length]),
        getZoom: () => map.zoom,
    };
    const L = {
        calls,
        map: (el, options) => { calls.push(["map", options]); return map; },
        tileLayer: (url, options) => Object.assign(layer(), { kind: "tiles", url, options }),
        Icon: { Default: {} },
        layerGroup: () => Object.assign(layer(), { kind: "group", clearLayers: () => calls.push(["clear"]) }),
        polyline: (points) => { calls.push(["polyline", points.length]); return Object.assign(layer(), { kind: "line" }); },
        circleMarker: (at, options) => { calls.push(["dot", options.radius]); return Object.assign(layer(), { kind: "dot" }); },
        marker: (at) => {
            calls.push(["marker", at]);
            const m = Object.assign(layer(), { kind: "marker" });
            m.bindPopup = (node) => { calls.push(["popup", node.textContent]); return m; };
            m.openPopup = () => m;
            return m;
        },
        popup: () => {
            const p = {};
            p.setLatLng = (at) => { calls.push(["popupAt", at]); return p; };
            p.setContent = (node) => { calls.push(["popupText", node.textContent]); return p; };
            p.openOn = () => p;
            return p;
        },
    };
    return L;
}

function fakeAttrs(attrs) {
    return {
        attrs,
        listeners: {},
        getAttribute(name) { return Object.prototype.hasOwnProperty.call(this.attrs, name) ? this.attrs[name] : null; },
        setAttribute(name, value) { this.attrs[name] = String(value); },
        removeAttribute(name) { delete this.attrs[name]; },
        hasAttribute(name) { return Object.prototype.hasOwnProperty.call(this.attrs, name); },
        addEventListener(type, fn) { this.listeners[type] = fn; },
    };
}

// The Locate map's chip, as device_locate.html gives it: hours, the menu's word, the chip's word.
const TRAILS = [["0", "Ingen spor", "Spor"], ["6", "6 t", "6 t"], ["12", "12 t", "12 t"], ["24", "24 t", "24 t"], ["48", "48 t", "48 t"]];
// The Locations page's spans.
const SPANS = ["12", "24", "168", "0"];

/**
 * A fake page: the map box with `box` attributes - the Locate page (`data-trail`, the chip) unless
 * `data-list` makes it the Locations page (`data-span`, the span pick) -, the fix rows (Locations),
 * `answers` maps a fetched URL to its JSON. Browser storage throws: nothing may use it.
 */
function fakePage({ box = {}, answers = {}, fixes = [] } = {}) {
    const fetched = [];
    const list = Object.prototype.hasOwnProperty.call(box, "data-list");
    const own = list ? { "data-span": "12" } : { "data-trail": "12" };
    const mapBox = fakeAttrs({ "data-locate": "3", "data-shown": "2026-10-20T10:00:00.000Z", "data-shown-text": "10 min ago · within 40 m", "data-newest-age": "3 days ago", "data-w-newest": "Newest location", ...own, ...box });
    const scrolled = [];
    mapBox.scrollIntoView = (options) => scrolled.push(options);
    mapBox.querySelector = () => ({ id: "map" });
    const shown = list ? mapBox.attrs["data-span"] : mapBox.attrs["data-trail"];
    const links = (list ? SPANS.map((s) => [s, s, s]) : TRAILS).map(([s, words, face]) => {
        const a = fakeAttrs({ "data-span": s, "data-face": face, role: "radio", "aria-checked": s === shown ? "true" : "false", href: `/x?trail=${s}` });
        a.textContent = words;
        a.closest = () => a;
        return a;
    });
    const word = { textContent: "server's" };
    const face = fakeAttrs({ "aria-label": "server's", "data-label": "Spor" });
    face.querySelector = (sel) => (sel === "[data-trail-face]" ? word : null);
    const doc = {
        activeElement: null,
        listeners: {},
        addEventListener(type, fn, capture) { doc.listeners[type] = { fn, capture }; },
        querySelector: (selector) => ({
            "[data-locate]": mapBox,
            "[data-span-pick]": pick,
        })[selector] || null,
        querySelectorAll: (selector) => (selector === "[data-fix]" ? fixRows : []),
        getElementById: () => null,
        createElement: () => ({ textContent: "" }),
    };
    face.focus = () => { doc.activeElement = face; };
    const pick = fakeAttrs({ "data-span-pick": "" });
    pick.querySelectorAll = () => links;
    pick.querySelector = (sel) => (sel === "summary" ? face : null);
    pick.contains = (other) => other === pick || other === face || links.includes(other);
    const fixRows = fixes.map((f) => fakeAttrs({ "data-fix": "", "data-lat": f[0], "data-lng": f[1], "data-text": f[2] }));
    const replaced = [];
    const win = {
        document: doc,
        PointerEvent: function () {},
        location: { search: "", replace: (url) => replaced.push(url) },
        get localStorage() { throw new Error("storage is not used"); },
        fetch: (url) => {
            fetched.push(url);
            const answer = Object.prototype.hasOwnProperty.call(answers, url) ? answers[url] : [];
            return Promise.resolve({ ok: true, json: () => Promise.resolve(answer) });
        },
        setInterval: () => 1,
        clearInterval: () => {},
    };
    return { win, doc, mapBox, links, pick, face, word, fixRows, fetched, replaced, scrolled };
}

const point = (lat, at, newest) => ({ latitude: lat, longitude: 10, captured_at: at, ...(newest ? { newest: true } : {}) });
const settle = () => new Promise((resolve) => setImmediate(resolve));

test("the map loads the trail's points, draws the trail with a dot per fix and the newest as the marker", async () => {
    const L = fakeLeaflet();
    const page = fakePage({
        answers: {
            "/devices/3/locations.json?since=12": [point(1, "a"), point(2, "b"), point(3, "2026-10-20T10:00:00.000Z")],
        },
    });
    install(page.win, L);
    await settle();
    assert.deepStrictEqual(page.fetched, ["/devices/3/locations.json?since=12"]);
    assert.deepStrictEqual(L.calls[0], ["map", { preferCanvas: true }]);
    assert.strictEqual(L.Icon.Default.imagePath, "/static/leaflet/images/");
    const drawn = L.calls.filter((c) => ["polyline", "dot", "marker", "popup", "fitBounds"].includes(c[0]));
    assert.deepStrictEqual(drawn, [
        ["polyline", 3],
        ["dot", 3],
        ["dot", 3],
        ["marker", [3, 10]],
        ["popup", "10 min ago · within 40 m"],
        ["fitBounds", 3],
    ]);
});

test("the newest fix outside the trail keeps the marker and joins no trail", async () => {
    const L = fakeLeaflet();
    const page = fakePage({ answers: { "/devices/3/locations.json?since=12": [point(9, "old", true)] } });
    install(page.win, L);
    await settle();
    const drawn = L.calls.filter((c) => ["polyline", "dot", "marker", "popup"].includes(c[0]));
    assert.deepStrictEqual(drawn, [["polyline", 0], ["marker", [9, 10]], ["popup", "Newest location"]]);
});

test("every load starts without a trail: the newest fix alone, nothing remembered", async () => {
    const L = fakeLeaflet();
    const page = fakePage({
        box: { "data-trail": "0" },
        answers: { "/devices/3/locations.json?newest=1": [point(9, "2026-10-20T10:00:00.000Z", true)] },
    });
    install(page.win, L);
    await settle();
    assert.deepStrictEqual(page.fetched, ["/devices/3/locations.json?newest=1"]);
    const drawn = L.calls.filter((c) => ["polyline", "dot", "marker"].includes(c[0]));
    assert.deepStrictEqual(drawn, [["polyline", 0], ["marker", [9, 10]]]);
    assert.strictEqual(page.word.textContent, "Spor");
    assert.strictEqual(page.face.getAttribute("aria-label"), "Spor, Ingen spor");
    assert.deepStrictEqual(page.links.map((a) => a.getAttribute("aria-checked")), ["true", "false", "false", "false", "false"]);
});

test("the chip's choice fetches with since, redraws in place, says its word and closes the menu", async () => {
    const L = fakeLeaflet();
    const page = fakePage({
        box: { "data-trail": "0" },
        answers: { "/devices/3/locations.json?since=24": [point(1, "a"), point(2, "b")] },
    });
    install(page.win, L);
    await settle();
    page.pick.setAttribute("open", "");
    page.doc.activeElement = page.links[3];
    let prevented = false;
    page.pick.listeners.click({ target: page.links[3], preventDefault: () => { prevented = true; } });
    await settle();
    assert.ok(prevented, "no navigation, nothing that can jump");
    assert.deepStrictEqual(page.fetched, ["/devices/3/locations.json?newest=1", "/devices/3/locations.json?since=24"]);
    assert.deepStrictEqual(page.links.map((a) => a.getAttribute("aria-checked")), ["false", "false", "false", "true", "false"]);
    assert.deepStrictEqual(page.links.map((a) => a.getAttribute("role")), ["radio", "radio", "radio", "radio", "radio"]);
    assert.strictEqual(page.word.textContent, "24 t");
    assert.strictEqual(page.face.getAttribute("aria-label"), "Spor, 24 t");
    assert.ok(!page.pick.hasAttribute("open"), "the menu closed");
    assert.strictEqual(page.doc.activeElement, page.face, "the focus back on the chip");
    assert.ok(L.calls.filter((c) => c[0] === "clear").length >= 2, "the old trail went");
    // "Ingen spor" again: the newest fix alone.
    page.pick.listeners.click({ target: page.links[0], preventDefault: () => {} });
    await settle();
    assert.strictEqual(page.fetched[2], "/devices/3/locations.json?newest=1");
    assert.strictEqual(page.word.textContent, "Spor");
});

test("Escape and a tap outside close the chip's menu; a tap inside doesn't", async () => {
    const page = fakePage();
    install(page.win, fakeLeaflet());
    await settle();
    const { keydown, pointerdown } = page.doc.listeners;
    assert.ok(pointerdown.capture, "before the map hears the tap");
    // Shut: Escape is left to others (map-full.js's full screen).
    let prevented = false;
    keydown.fn({ key: "Escape", preventDefault: () => { prevented = true; } });
    assert.ok(!prevented);
    page.pick.setAttribute("open", "");
    keydown.fn({ key: "Escape", preventDefault: () => { prevented = true; } });
    assert.ok(prevented && !page.pick.hasAttribute("open"));
    assert.strictEqual(page.doc.activeElement, page.face);
    page.pick.setAttribute("open", "");
    pointerdown.fn({ target: page.links[2] });
    assert.ok(page.pick.hasAttribute("open"), "a tap on the menu");
    pointerdown.fn({ target: page.mapBox });
    assert.ok(!page.pick.hasAttribute("open"), "a tap on the map");
});

test("on the Locations page the pick's link opens the page with its span, never a remembered one", async () => {
    const page = fakePage({ box: { "data-list": "", "data-span": "0" } });
    install(page.win, fakeLeaflet());
    await settle();
    assert.deepStrictEqual(page.fetched, ["/devices/3/locations.json?since=0"]);
    assert.deepStrictEqual(page.replaced, []);
    let prevented = false;
    page.pick.listeners.click({ target: page.links[1], preventDefault: () => { prevented = true; } });
    // The page opens with its span in place of this entry: Back goes to Locate (qa-r5-a-code N1).
    assert.ok(prevented, "no new history entry");
    assert.deepStrictEqual(page.replaced, ["/x?trail=24"]);
    assert.ok(!page.doc.listeners.keydown, "no chip, no Escape of its own");
});

test("a Locations row scrolls the map into view, then pans to its fix with its words", async () => {
    const L = fakeLeaflet();
    const page = fakePage({ box: { "data-list": "" }, fixes: [["59.91", "10.75", "10:58 · ± 25 m"]] });
    install(page.win, L);
    await settle();
    const row = page.fixRows[0];
    assert.strictEqual(row.getAttribute("role"), "button");
    assert.strictEqual(row.getAttribute("tabindex"), "0");
    row.listeners.click();
    // No <main> scroller (a page whose window scrolls): scrollIntoView.
    assert.deepStrictEqual(page.scrolled, [{ block: "start" }]);
    const after = L.calls.slice(L.calls.findIndex((c) => c[0] === "popupAt") - 1);
    assert.deepStrictEqual(after, [
        ["setView", [59.91, 10.75], 16],
        ["popupAt", [59.91, 10.75]],
        ["popupText", "10:58 · ± 25 m"],
    ]);
    // The keyboard too.
    let prevented = false;
    row.listeners.keydown({ key: "Enter", preventDefault: () => { prevented = true; } });
    assert.ok(prevented);
    assert.strictEqual(page.scrolled.length, 2);
});

// In the shell the map's top goes 8 px under the status bar's strip (<main> has no top padding since
// design 84) by an offset in the scroll, not scroll-margin-top (Safari 14.1; the floor is 14.0).
test("in the shell a Locations row scrolls <main> to put the map under the status bar's strip", async () => {
    const page = fakePage({ box: { "data-list": "" }, fixes: [["1", "2", "t"]] });
    const main = { scrollTop: 900, getBoundingClientRect: () => ({ top: 0 }) };
    page.mapBox.getBoundingClientRect = () => ({ top: 60 - (main.scrollTop - 900) - 900 });
    const query = page.win.document.querySelector;
    const strip = { getBoundingClientRect: () => ({ height: 47 }) };
    page.win.document.querySelector = (selector) => (selector === "main" ? main : selector === ".top-strip" ? strip : query(selector));
    page.win.getComputedStyle = () => ({ overflowY: "auto", paddingTop: "0px" });
    install(page.win, fakeLeaflet());
    await settle();
    page.fixRows[0].listeners.click();
    // The box was 840 px above the screen's top: it now sits 55 px down, 8 px under the 47 px strip.
    assert.strictEqual(main.scrollTop, 900 - 840 - 47 - 8);
    assert.deepStrictEqual(page.scrolled, [], "no scrollIntoView");
});

test("the trail takes the page's --map-trail, else vibb's dark peach", () => {
    const win = (value) => ({
        document: { documentElement: {} },
        getComputedStyle: () => ({ getPropertyValue: (name) => (name === "--map-trail" ? value : "") }),
    });
    assert.strictEqual(trailColour(win(" #123456")), "#123456");
    assert.strictEqual(trailColour(win("")), "#A64B25");
    assert.strictEqual(trailColour({ document: { documentElement: {} } }), "#A64B25");
});

test("no map box or no Leaflet: nothing happens", () => {
    const page = fakePage();
    page.win.document.querySelector = () => null;
    assert.strictEqual(install(page.win, fakeLeaflet()), null);
    assert.strictEqual(install(fakePage().win, undefined), null);
});

test("a phone's zones are circles with their names as text, fetched only when it has any", async () => {
    const L = fakeLeaflet();
    const circles = [];
    L.circle = (at, options) => {
        const c = { kind: "circle" };
        c.addTo = () => c;
        c.bindTooltip = (node) => { circles.push([at, options.radius, node.textContent]); return c; };
        return c;
    };
    const page = fakePage({
        box: { "data-zones": "" },
        answers: {
            "/devices/3/zones.json": [
                { id: 1, name: "<b>Home</b>", latitude: 59.9, longitude: 10.7, radius_m: 150, here: true },
                { id: 2, name: "School", latitude: 59.95, longitude: 10.75, radius_m: 400, here: false },
                { id: 3, name: "Broken", latitude: "x", longitude: 10, radius_m: 100 },
            ],
        },
    });
    install(page.win, L);
    await settle();
    await settle();
    assert.ok(page.fetched.includes("/devices/3/zones.json"));
    assert.deepStrictEqual(circles, [
        [[59.9, 10.7], 150, "<b>Home</b>"],
        [[59.95, 10.75], 400, "School"],
    ], "the name is text, never HTML; a zone that isn't numbers isn't drawn");
    // Asked once the locations settled, whatever answers first (code QA Q-7).
    assert.deepStrictEqual(page.fetched.slice(0, 2), ["/devices/3/locations.json?since=12", "/devices/3/zones.json"]);
    // Without zones nothing is asked.
    const none = fakePage();
    install(none.win, fakeLeaflet());
    await settle();
    assert.ok(!none.fetched.some((u) => u.includes("zones.json")));
});

test("a span without points shows the zones, never the world, in either order of the answers", async () => {
    const zoneLeaflet = () => {
        const L = fakeLeaflet();
        L.circle = () => {
            const c = {};
            c.addTo = () => c;
            c.bindTooltip = () => c;
            return c;
        };
        return L;
    };
    const zones = [{ id: 1, name: "Home", latitude: 59.9, longitude: 10.7, radius_m: 150 }];
    // No fix in the span: the zone's view, after the world view the empty trail set first.
    const L = zoneLeaflet();
    const page = fakePage({ box: { "data-zones": "" }, answers: { "/devices/3/zones.json": zones } });
    const api = install(page.win, L);
    await api.zonesLoaded;
    const views = L.calls.filter((c) => c[0] === "setView");
    assert.deepStrictEqual(views[views.length - 1], ["setView", [59.9, 10.7], 15]);
    // Points in the span: the trail's view stays, the zones don't move it.
    const L2 = zoneLeaflet();
    const withPoints = fakePage({
        box: { "data-zones": "" },
        answers: { "/devices/3/zones.json": zones, "/devices/3/locations.json?since=12": [point(1, "a"), point(2, "b")] },
    });
    await install(withPoints.win, L2).zonesLoaded;
    assert.ok(!L2.calls.some((c) => c[0] === "setView"), "the trail's fitBounds is the view");
    // A later span with no points shows the zones again, not the world.
    page.pick.listeners.click({ target: page.links[1], preventDefault: () => {} });
    await settle();
    const later = L.calls.filter((c) => c[0] === "setView");
    assert.deepStrictEqual(later[later.length - 1], ["setView", [59.9, 10.7], 15]);
});

test("the wait asks for the answer in the page's language and words it with the page's words", async () => {
    const answers = {
        "/devices/3/locate-result.json?lang=nb": { id: 7, result: "location is off for this device", text: "Posisjon er av på telefonen" },
    };
    const page = fakePage({ box: { "data-waiting": "", "data-lang": "nb" }, answers });
    const wait = fakeAttrs({
        "data-w-answered": "Telefonen svarte: {answer}",
        "data-w-no-answer": "Ikke noe svar ennå.",
    });
    wait.textContent = "Venter på en ny posisjon…";
    page.win.document.getElementById = (id) => (id === "fix_wait" ? wait : null);
    let tick = null;
    let cleared = 0;
    page.win.setInterval = (fn) => { tick = fn; return 1; };
    page.win.clearInterval = () => { cleared += 1; };
    install(page.win, fakeLeaflet());
    await settle();
    tick();
    await settle();
    assert.ok(page.fetched.includes("/devices/3/locate-result.json?lang=nb"), page.fetched.join(" "));
    assert.strictEqual(wait.textContent, "Telefonen svarte: Posisjon er av på telefonen");
    assert.ok(cleared >= 1, "a failure ends the wait");
    // No answer within the minute: the page's own words.
    const silent = fakePage({ box: { "data-waiting": "" } });
    const line = fakeAttrs({ "data-w-no-answer": "No answer yet." });
    silent.win.document.getElementById = () => line;
    let tickSilent = null;
    silent.win.setInterval = (fn) => { tickSilent = fn; return 1; };
    install(silent.win, fakeLeaflet());
    for (let i = 0; i < 12; i++) tickSilent();
    await settle();
    assert.ok(silent.fetched.includes("/devices/3/locate-result.json"), "no data-lang: no ?lang=");
    assert.strictEqual(line.textContent, "No answer yet.");
});

// Design 85 revision 3: the Locate page draws the newest fix as the Alle view's marker.
function markerLeaflet() {
    const L = fakeLeaflet();
    // As Leaflet 1.9: a marker's element exists only once the map has a view, then its "add" fires.
    let ready = false;
    const waiting = [];
    const map = L.map;
    L.map = (el, options) => {
        const m = map(el, options);
        const view = () => {
            ready = true;
            while (waiting.length) waiting.shift()();
        };
        const fitBounds = m.fitBounds;
        m.fitBounds = (all, fitOptions) => { fitBounds(all); L.calls.push(["fitOptions", fitOptions]); view(); };
        const setView = m.setView;
        m.setView = (at, zoom) => { setView(at, zoom); view(); return m; };
        return m;
    };
    L.control = { zoom: (options) => ({ addTo: () => L.calls.push(["zoom", options.position]) }) };
    L.divIcon = (options) => ({ options });
    L.circle = (at, options) => {
        L.calls.push(["circle", at, options.radius, options.dashArray]);
        return { addTo() { return this; } };
    };
    L.marker = (at, options) => {
        const el = fakeAttrs({});
        const handlers = {};
        L.calls.push(["marker", at, options && options.icon ? options.icon.options.html : null]);
        const m = { getElement: () => (ready ? el : undefined), el };
        m.on = (type, fn) => { handlers[type] = fn; return m; };
        m.addTo = () => {
            const added = () => { if (handlers.add) handlers.add(); };
            if (ready) added(); else waiting.push(added);
            return m;
        };
        // The bubble (design 88 revision 2): its first line's words, then the node itself.
        m.bindPopup = (node, popupOptions) => { L.calls.push(["popup", node.children[0].textContent, popupOptions && popupOptions.className, node]); return m; };
        m.openPopup = () => { L.calls.push(["open"]); return m; };
        L.last = m;
        return m;
    };
    return L;
}

function fakeNode(tag) {
    return {
        tag, className: "", textContent: "", attrs: {}, children: [],
        get firstChild() { return this.children[0] || null; },
        setAttribute(k, v) { this.attrs[k] = String(v); },
        appendChild(c) { this.children.push(c); return c; },
        removeChild(c) { this.children.splice(this.children.indexOf(c), 1); },
    };
}

const MARK = {
    "data-marker-tone": "tone-sky",
    "data-marker-initial": "E",
    "data-marker-tag": "10 min",
    "data-marker-label": "Emma, 10 min ago, within 40 m",
};

test("the Locate page's newest fix is the phone's avatar with its tag and accuracy circle, its popup on a tap", async () => {
    const L = markerLeaflet();
    const shownAt = "2026-10-20T10:00:00.000Z";
    const page = fakePage({
        box: { ...MARK, "data-marker-fresh": "", "data-chips": "" },
        answers: { "/devices/3/locations.json?since=12": [point(1, "a"), { ...point(3, shownAt), accuracy_meters: 40 }] },
    });
    page.win.document.createElement = fakeNode;
    install(page.win, L);
    await settle();
    assert.deepStrictEqual(L.calls[0], ["map", { preferCanvas: true, zoomControl: false }]);
    assert.ok(L.calls.some((c) => c[0] === "zoom" && c[1] === "bottomright"));
    assert.deepStrictEqual(L.calls.find((c) => c[0] === "circle"), ["circle", [3, 10], 40, null]);
    const html = L.calls.find((c) => c[0] === "marker")[2];
    assert.strictEqual(html.className, "all-mk");
    const [av, tag] = html.children;
    assert.strictEqual(av.className, "avatar tone-sky");
    assert.strictEqual(av.textContent, "E");
    assert.strictEqual(tag.className, "all-tag");
    assert.strictEqual(tag.textContent, "10 min");
    assert.deepStrictEqual(L.calls.find((c) => c[0] === "popup").slice(0, 3), ["popup", "10 min ago · within 40 m", "all-popup"]);
    assert.ok(!L.calls.some((c) => c[0] === "open"), "the tag says the age; the bubble waits for a tap");
    // The chips have the top: the fit keeps 64 px clear there.
    assert.deepStrictEqual(L.calls.find((c) => c[0] === "fitOptions")[1], { maxZoom: 16, paddingTopLeft: [30, 64], paddingBottomRight: [30, 30] });
    // The first draw is spoken once the map has its view (the element comes with it).
    assert.strictEqual(L.last.el.getAttribute("role"), "button");
    assert.strictEqual(L.last.el.getAttribute("aria-label"), "Emma, 10 min ago, within 40 m");
});

test("an old fix is the grey avatar with the clock tag and a dashed circle; a newer fix has no tag", async () => {
    const L = markerLeaflet();
    const page = fakePage({
        box: { ...MARK, "data-marker-photo": "/phone-avatars/abc" },
        answers: { "/devices/3/locations.json?since=12": [{ ...point(3, "2026-10-20T10:00:00.000Z"), accuracy_meters: 12 }] },
    });
    page.win.document.createElement = fakeNode;
    install(page.win, L);
    await settle();
    assert.deepStrictEqual(L.calls.find((c) => c[0] === "circle"), ["circle", [3, 10], 12, "4 4"]);
    const [av, tag] = L.calls.find((c) => c[0] === "marker")[2].children;
    assert.strictEqual(av.className, "avatar tone-sky all-av-old");
    assert.strictEqual(av.children[0].attrs.src, "/phone-avatars/abc");
    assert.strictEqual(tag.className, "all-tag all-tag-old");
    // Without chips: the plain padding.
    assert.deepStrictEqual(L.calls.find((c) => c[0] === "fitOptions")[1], { maxZoom: 16, padding: [30, 30] });
    assert.strictEqual(L.last.el.getAttribute("aria-label"), "Emma, 10 min ago, within 40 m");
    // A fix newer than the one the page shows: fresh, no tag; no circle without an accuracy.
    const L2 = markerLeaflet();
    const newer = fakePage({ box: { ...MARK }, answers: { "/devices/3/locations.json?since=12": [point(4, "later")] } });
    newer.win.document.createElement = fakeNode;
    install(newer.win, L2);
    await settle();
    const node = L2.calls.find((c) => c[0] === "marker")[2];
    assert.deepStrictEqual(node.children.map((c) => c.className), ["avatar tone-sky"]);
    assert.ok(!L2.calls.some((c) => c[0] === "circle"));
    assert.strictEqual(L2.last.el.getAttribute("aria-label"), "Newest location");
});

// Design 88 revision 2: the box under the map went; the bubble says what only it said.
test("the bubble says the fix's words, the hidden fresh/old word and every further line the box carries", () => {
    const doc = { createElement: fakeNode };
    const box = fakeAttrs({
        "data-fix-seen": "Older position",
        "data-fix-still": "Hasn't moved since 14:02",
        "data-fix-aged": "Last seen 9 days ago",
        "data-fix-before-off": "Last position before the phone went off",
        "data-fix-title": "24 Oct 2026, 08:14:05 CEST · gps · test location",
    });
    const node = bubble(doc, box, "3 h ago · within 40 m · at School", true);
    assert.strictEqual(node.className, "one-bubble");
    const [first, ...rest] = node.children;
    assert.strictEqual(first.textContent, "3 h ago · within 40 m · at School");
    assert.strictEqual(first.children[0].className, "visually-hidden");
    assert.strictEqual(first.children[0].textContent, " Older position");
    assert.deepStrictEqual(rest.map((c) => [c.className, c.textContent]), [
        ["one-still", "Hasn't moved since 14:02"],
        ["one-aged", "Last seen 9 days ago"],
        ["one-before-off", "Last position before the phone went off"],
        ["one-title", "24 Oct 2026, 08:14:05 CEST · gps · test location"],
    ]);
    // Words the phone sent stay text, never markup (security review H2).
    const odd = bubble(doc, fakeAttrs({ "data-fix-title": "<img src=x> · gps" }), "now", true);
    assert.strictEqual(odd.children[1].textContent, "<img src=x> · gps");
    assert.deepStrictEqual(odd.children[1].children, []);
    // Only the lines that apply; a fix newer than the one rendered has its one line alone.
    assert.strictEqual(bubble(doc, fakeAttrs({}), "now", true).children.length, 1);
    const newer = bubble(doc, box, "Newest location", false);
    assert.strictEqual(newer.children.length, 1);
    assert.deepStrictEqual(newer.children[0].children, []);
});

test("the Locate page's marker opens that bubble", async () => {
    const L = markerLeaflet();
    const page = fakePage({
        box: { ...MARK, "data-marker-fresh": "", "data-fix-seen": "Recent", "data-fix-still": "Hasn't moved since 14:02" },
        answers: { "/devices/3/locations.json?since=12": [{ ...point(3, "2026-10-20T10:00:00.000Z"), accuracy_meters: 40 }] },
    });
    page.win.document.createElement = fakeNode;
    install(page.win, L);
    await settle();
    const node = L.calls.find((c) => c[0] === "popup")[3];
    assert.deepStrictEqual(node.children.map((c) => c.textContent), ["10 min ago · within 40 m", "Hasn't moved since 14:02"]);
    assert.strictEqual(node.children[0].children[0].textContent, " Recent");
});

// Design 167: the Følg row as device_locate.html draws it live (`data-follow` = the newest fix row's id).
function followPage(answers) {
    const L = markerLeaflet();
    const groups = [];
    const group = L.layerGroup;
    L.layerGroup = () => {
        const g = group();
        g.cleared = 0;
        g.clearLayers = () => { g.cleared += 1; };
        groups.push(g);
        return g;
    };
    const marker = L.marker;
    L.marker = (at, options) => {
        const m = marker(at, options);
        m.setLatLng = (to) => { L.calls.push(["moved", to]); return m; };
        return m;
    };
    const circle = L.circle;
    L.circle = (at, options) => {
        const c = circle(at, options);
        c.setLatLng = (to) => { L.calls.push(["circleMoved", to]); return c; };
        c.setRadius = (r) => { L.calls.push(["radius", r]); return c; };
        return c;
    };
    const dot = L.circleMarker;
    L.circleMarker = (at, options) => { L.calls.push(["dotAt", at]); return dot(at, options); };
    L.map = ((make) => (el, options) => {
        const m = make(el, options);
        m.panTo = (at) => L.calls.push(["panTo", at]);
        m.on = (type, fn) => { m.handlers = m.handlers || {}; m.handlers[type] = fn; };
        return m;
    })(L.map);
    const page = fakePage({ box: { ...MARK, "data-trail": "0" }, answers });
    page.win.document.createElement = fakeNode;
    const parts = {
        live: fakeAttrs({}),
        rest: fakeAttrs({ hidden: "" }),
        value: { textContent: "30 min left" },
        line: { textContent: "" },
        info: fakeAttrs({ hidden: "" }),
    };
    const row = fakeAttrs({ "data-follow": "7" });
    row.querySelector = (sel) => parts[sel.replace("[data-follow-", "").replace("]", "")] || null;
    const update = fakeAttrs({ hidden: "" });
    const query = page.doc.querySelector;
    page.doc.querySelector = (sel) => (sel === "[data-follow]" ? row : query(sel));
    page.doc.getElementById = (id) => (id === "update-location" ? update : null);
    const timers = [];
    page.win.setInterval = (fn, ms) => { timers.push([fn, ms]); return timers.length; };
    page.cleared = [];
    page.win.clearInterval = (t) => page.cleared.push(t);
    return { L, groups, page, parts, update, timers };
}

const followFix = (id, lat, at) => ({ id, latitude: lat, longitude: 10, captured_at: at, accuracy_meters: 10 });

test("Følg's poll adds points in time order on their own layer, moves the marker, and a trail redraw keeps them", async () => {
    const { L, groups, page, parts, timers } = followPage({
        "/devices/3/locations.json?newest=1": [point(9, "2026-10-20T10:00:00.000Z", true)],
        "/devices/3/follow.json?after=7": {
            state: "live", line: "", orange: false, left: "24 min left",
            // A late queued fix arrives after a newer one: drawn in time order all the same.
            points: [followFix(9, 2, "2026-10-20T10:05:00.000Z"), followFix(8, 1, "2026-10-20T10:04:00.000Z")],
        },
        "/devices/3/locations.json?since=24": [point(5, "2026-10-20T09:00:00.000Z"), point(6, "2026-10-20T09:30:00.000Z")],
    });
    install(page.win, L);
    await settle();
    await settle();
    assert.deepStrictEqual(timers.map((t) => t[1]), [10000]);
    assert.ok(page.fetched.includes("/devices/3/follow.json?after=7"));
    assert.deepStrictEqual(L.calls.filter((c) => c[0] === "dotAt").map((c) => c[1]), [[1, 10], [2, 10]]);
    const markers = L.calls.filter((c) => c[0] === "marker");
    assert.deepStrictEqual(markers[markers.length - 1][1], [2, 10], "the marker on Følg's newest fix");
    assert.strictEqual(parts.value.textContent, "24 min left");
    assert.strictEqual(parts.line.textContent, "");
    const followLayer = groups[2];
    assert.strictEqual(followLayer.cleared, 1);
    // The chip's trail: the map's own layer is redrawn, Følg's isn't, and its newest keeps the marker.
    page.pick.listeners.click({ target: page.links[3], preventDefault: () => {} });
    await settle();
    assert.strictEqual(followLayer.cleared, 1);
    const after = L.calls.filter((c) => c[0] === "marker");
    assert.deepStrictEqual(after[after.length - 1][1], [2, 10]);
    // The next poll asks after the highest row id seen; its newer fix moves the marker drawn - no new marker, so an
    // open bubble stays open (code QA L6).
    page.win.fetch = ((fetch) => (url) => {
        if (url === "/devices/3/follow.json?after=9") {
            page.fetched.push(url);
            const answer = { state: "live", line: "", orange: false, left: "23 min left", points: [followFix(10, 3, "2026-10-20T10:06:00.000Z")] };
            return Promise.resolve({ ok: true, json: () => Promise.resolve(answer) });
        }
        return fetch(url);
    })(page.win.fetch);
    const markersBefore = L.calls.filter((c) => c[0] === "marker").length;
    timers[0][0]();
    await settle();
    await settle();
    assert.strictEqual(page.fetched[page.fetched.length - 1], "/devices/3/follow.json?after=9");
    assert.strictEqual(L.calls.filter((c) => c[0] === "marker").length, markersBefore, "the marker moved, not drawn again");
    assert.deepStrictEqual(L.calls.filter((c) => c[0] === "moved").pop(), ["moved", [3, 10]]);
    assert.deepStrictEqual(L.calls.filter((c) => c[0] === "circleMoved").pop(), ["circleMoved", [3, 10]]);
    assert.strictEqual(parts.value.textContent, "23 min left");
});

test("Følg's orange line and its (i) come with the server's words; a hidden page isn't polled", async () => {
    const { L, page, parts, timers } = followPage({
        "/devices/3/follow.json?after=7": { state: "stale", line: "Last position 14:02", orange: true, left: "12 min left", points: [] },
    });
    install(page.win, L);
    await settle();
    await settle();
    assert.strictEqual(parts.value.textContent, "12 min left");
    assert.strictEqual(parts.line.textContent, "Last position 14:02");
    assert.ok(!parts.info.hasAttribute("hidden"));
    const asked = page.fetched.length;
    page.doc.visibilityState = "hidden";
    timers[0][0]();
    assert.strictEqual(page.fetched.length, asked, "nothing asked while hidden");
});

test("Følg's end swaps the row's states in place, shows Update Location again and stops - no page fetch", async () => {
    const { L, page, parts, update } = followPage({
        "/devices/3/follow.json?after=7": { state: "over", line: "", orange: false, left: "", points: [] },
    });
    install(page.win, L);
    await settle();
    await settle();
    assert.ok(parts.live.hasAttribute("hidden"));
    assert.ok(!parts.rest.hasAttribute("hidden"));
    assert.ok(!update.hasAttribute("hidden"));
    assert.deepStrictEqual(page.cleared, [1]);
    assert.deepStrictEqual(page.replaced, [], "the page isn't fetched again");
});

test("a Følg row at rest isn't polled", async () => {
    const { L, page, parts, timers } = followPage({});
    parts.live.setAttribute("hidden", "");
    install(page.win, L);
    await settle();
    assert.deepStrictEqual(timers, []);
    assert.ok(!page.fetched.some((u) => u.indexOf("follow.json") >= 0));
});
