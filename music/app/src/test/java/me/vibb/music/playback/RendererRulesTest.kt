package me.vibb.music.playback

import me.vibb.music.Fixtures.entry
import me.vibb.music.logic.NetCaps
import me.vibb.music.logic.SPOTIFY_CONTEXT_KEY
import me.vibb.music.model.Entry
import me.vibb.music.model.PlayItem
import me.vibb.music.model.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The service's renderer rules for Spotify (design 26c §5.10, step 5b), the pure half of §5.10's service
 * tests: which renderer plays an entry, a Spotify item's playability (the network, never GONE), a start or a
 * step never moving to another Spotify item, the MediaItem's uri, the call rule's "paused", the natural
 * advance sending nothing, and `unplayable` recorded. GuardsTest pins the service's sites that ask them.
 */
class RendererRulesTest {
    private fun spotify(kind: String = "playlist", mode: String = "list"): Entry =
        entry(6, Source.SPOTIFY, target = "spotify:$kind:FAKEid6", cache = 0).copy(spotifyMode = mode)

    private val wifi = NetCaps(internet = true, notMetered = true, notRoaming = true, physical = true)
    private val mobile = NetCaps(internet = true, notMetered = false, notRoaming = true, physical = true)
    private val roaming = NetCaps(internet = true, notMetered = false, notRoaming = false, physical = true)

    @Test
    fun `a Spotify entry plays on Spotify's web player, every other on the phone's own player`() {
        assertEquals(RendererKind.SPOTIFY, phoneRendererFor(spotify()))
        assertEquals(RendererKind.SPOTIFY, phoneRendererFor(spotify("show")))
        for (source in listOf(Source.NRK, Source.RSS, Source.OWN, Source.STORYTEL)) assertEquals(source.name, RendererKind.LOCAL, phoneRendererFor(entry(1, source)))
        assertTrue("both are the phone's", phoneRendererFor(spotify()).onPhone && phoneRendererFor(entry(1)).onPhone)
    }

    @Test
    fun `a Spotify item plays by the network gate alone - no copy, no url, never GONE (QA H1)`() {
        val s = spotify()
        val track = item(null)
        for (kind in listOf(RendererKind.LOCAL, RendererKind.SPOTIFY)) {
            assertTrue(itemPlayable(kind, s, track, hasCopy = false, wifi, streamMobileData = false, mintBlocked = false))
            assertFalse("streaming on mobile data not allowed", itemPlayable(kind, s, track, false, mobile, false, false))
            assertTrue("the parent's streaming switch", itemPlayable(kind, s, track, false, mobile, true, false))
            assertFalse("never roaming", itemPlayable(kind, s, track, false, roaming, true, false))
            assertFalse("offline", itemPlayable(kind, s, track, false, null, true, false))
        }
        // the phone's other items: unchanged
        val url = item("https://cdn.example.org/k.mp3")
        assertFalse("a url-less feed item without a copy is gone", itemPlayable(RendererKind.LOCAL, entry(2), track, false, wifi, false, false))
        assertTrue("a copy plays offline", itemPlayable(RendererKind.LOCAL, entry(2), url, true, null, false, false))
        assertFalse(itemPlayable(RendererKind.LOCAL, entry(2), url, false, null, false, false))
        assertTrue("a room fetches by itself", itemPlayable(RendererKind.SONOS, entry(2), url, false, null, false, false))
    }

    private fun item(url: String?) = PlayItem(7, "160661", "En", url, false, 700_000)

    @Test
    fun `design 158 D17 - a Storytel book without a copy streams through the gate unless its mint is blocked`() {
        val book = entry(7, Source.STORYTEL, target = "storytel:series:4242")
        val b = item(null)
        assertTrue("streams on Wi-Fi", itemPlayable(RendererKind.LOCAL, book, b, false, wifi, false, mintBlocked = false))
        assertFalse("the gate shut: NEEDS_NETWORK", itemPlayable(RendererKind.LOCAL, book, b, false, mobile, false, false))
        assertTrue("the streaming switch on", itemPlayable(RendererKind.LOCAL, book, b, false, mobile, true, false))
        assertFalse("a login that can't mint, or no_audio today", itemPlayable(RendererKind.LOCAL, book, b, false, wifi, false, mintBlocked = true))
        assertTrue("a copy plays whatever the mint", itemPlayable(RendererKind.LOCAL, book, b, true, null, false, mintBlocked = true))
        assertTrue("a room mints by itself", itemPlayable(RendererKind.SONOS, book, b, false, null, false, true))
        assertTrue(streamable(book, b))
        assertFalse(streamable(entry(2), b))
        assertTrue("a streamed book's failure is recorded", recordsItemError(book, hasUrl = false))
        assertFalse(recordsItemError(entry(2), hasUrl = false))
    }

    @Test
    fun `a start or a step on a Spotify entry is all or none - never another item`() {
        val s = spotify()
        assertEquals(3, playableIndex(s, 5, 3, forward = true, wrap = true) { true })
        assertNull("the network refused: no index, never the next", playableIndex(s, 5, 3, forward = true, wrap = true) { false })
        assertNull("out of the queue", playableIndex(s, 5, 5, forward = true, wrap = false) { true })
        var asked = 0
        assertNull(playableIndex(s, 5, 0, forward = true, wrap = true) { asked++; it != 0 })
        assertEquals("only the index itself is asked", 1, asked)
        // every other entry: the first playable on, as before
        assertEquals(4, playableIndex(entry(2), 5, 3, forward = true, wrap = true) { it == 4 })
        assertEquals(0, playableIndex(entry(2), 5, 3, forward = true, wrap = true) { it == 0 })
    }

    @Test
    fun `a Spotify MediaItem's uri - a track, an episode, a context's target - and nothing for a bad target`() {
        assertEquals("spotify:track:k1", spotifyItemUri(spotify("playlist"), "k1"))
        assertEquals("spotify:track:k1", spotifyItemUri(spotify("album"), "k1"))
        assertEquals("spotify:episode:k1", spotifyItemUri(spotify("show"), "k1"))
        assertEquals("spotify:episode:k1", spotifyItemUri(spotify("episode"), "k1"))
        assertEquals("step 6's context item", "spotify:artist:FAKEid6", spotifyItemUri(spotify("artist", "context"), SPOTIFY_CONTEXT_KEY))
        assertEquals("the key is a track's in list mode", "spotify:track:context", spotifyItemUri(spotify("playlist"), SPOTIFY_CONTEXT_KEY))
        assertNull(spotifyItemUri(spotify().copy(target = "https://open.spotify.com/playlist/x"), "k1"))
    }

    @Test
    fun `the call rule counts a paused web player with its line as paused, a room's lines not (26c §5_8)`() {
        assertTrue(pausedForCall(showsPlaying = false, itemCount = 3, state = null))
        for (st in RendererState.entries.filter { !it.remote }) assertTrue(st.name, pausedForCall(false, 3, st))
        for (st in RendererState.entries.filter { it.remote }) assertFalse(st.name, pausedForCall(false, 3, st))
        assertFalse("playing", pausedForCall(true, 3, null))
        assertFalse("nothing loaded", pausedForCall(false, 0, RendererState.SPOTIFY_ELSEWHERE))
    }

    @Test
    fun `a natural advance resumes a heard item on the phone's own player only - Spotify sends nothing (QA M4)`() {
        assertTrue(resumesOnAdvance(auto = true, RendererKind.LOCAL))
        assertFalse(resumesOnAdvance(auto = true, RendererKind.SPOTIFY))
        assertFalse(resumesOnAdvance(auto = true, RendererKind.SONOS))
        assertFalse("a step is not an advance", resumesOnAdvance(auto = false, RendererKind.LOCAL))
    }

    @Test
    fun `an unplayable Spotify track goes into item_errors, like a listed url's stream`() {
        assertTrue("no url, still recorded", recordsItemError(spotify(), hasUrl = false))
        assertTrue(recordsItemError(entry(2), hasUrl = true))
        assertFalse("a withdrawn feed item without a copy", recordsItemError(entry(2), hasUrl = false))
        assertTrue("a streamed Storytel book (design 158 D21)", recordsItemError(entry(5, Source.STORYTEL), hasUrl = false))
    }

    @Test
    fun `a new queue is built for the renderer that will play it - the phone's for its entry, a room stays (qa-26c-merge-code M1)`() {
        val nrk = entry(2, Source.NRK)
        for (current in listOf(RendererKind.LOCAL, RendererKind.SPOTIFY)) {
            for (source in listOf(Source.NRK, Source.RSS, Source.OWN, Source.STORYTEL)) {
                assertEquals("$current + $source", RendererKind.LOCAL, queueKind(current, entry(2, source)))
            }
            assertEquals("$current + Spotify", RendererKind.SPOTIFY, queueKind(current, spotify()))
        }
        assertEquals(RendererKind.SONOS, queueKind(RendererKind.SONOS, nrk))
        assertEquals("a room keeps its renderer (its queue drops Spotify items)", RendererKind.SONOS, queueKind(RendererKind.SONOS, spotify()))
        // design 30's claim and stale check: the phone's own player's queues of every entry but own files
        assertTrue(claimsQueue(RendererKind.LOCAL, nrk))
        assertTrue(claimsQueue(RendererKind.LOCAL, entry(3, Source.RSS)))
        assertTrue(claimsQueue(RendererKind.LOCAL, entry(5, Source.STORYTEL)))
        assertFalse(claimsQueue(RendererKind.LOCAL, entry(4, Source.OWN)))
        assertFalse("the web player opens no cache", claimsQueue(RendererKind.SPOTIFY, spotify()))
        assertFalse(claimsQueue(RendererKind.SONOS, nrk))
    }

    /**
     * The QA's scenario (qa-26c-merge-code M1): a Spotify entry played (the attached renderer is the web player),
     * then a tap on an NRK episode whose cache holds a partial from another source. Its queue must be the phone's
     * own player's, so it claims the start item and the next and goes through `CacheThrough.queueRows`, where
     * `staleThrough` marks the partial: the item plays uncached, never the old bytes first. Before the fix the
     * queue was built with the attached renderer's kind (SPOTIFY) and skipped both.
     */
    @Test
    fun `after a Spotify play an NRK item with a stale partial goes through the claim and the stale check`() {
        val nrk = entry(2, Source.NRK)
        val afterSpotify = phoneRendererFor(spotify())
        assertEquals(RendererKind.SPOTIFY, afterSpotify)
        assertFalse("the merge's bug: the attached renderer's kind skipped the claim", claimsQueue(afterSpotify, nrk))
        val kind = queueKind(afterSpotify, nrk)
        assertEquals(RendererKind.LOCAL, kind)
        assertTrue("claimed, then CacheThrough.queueRows", claimsQueue(kind, nrk))
        // what queueRows then finds for the episode: bytes from another file under its key - stale, played uncached
        val url = "https://nrk.example.org/ep1.mp3?t=2"
        assertTrue(me.vibb.music.logic.staleThrough(done = false, rowSource = "https://nrk.example.org/other.mp3", itemUrl = url, cachedBytes = 1_000))
        assertTrue("an orphan's bytes too", me.vibb.music.logic.staleThrough(done = false, rowSource = null, itemUrl = url, cachedBytes = 1_000))
        // and the reverse: a Spotify tap while the phone's own player is attached claims nothing
        assertFalse(claimsQueue(queueKind(RendererKind.LOCAL, spotify()), spotify()))
    }

    @Test
    fun `N3 - the call is on by the launcher for every renderer, by the audio mode on a room and on the web player`() {
        for (kind in RendererKind.entries) {
            assertTrue("$kind: the launcher's word", callOn(launcherInCall = true, modeInCall = false, kind))
            assertFalse(callOn(launcherInCall = false, modeInCall = false, kind))
        }
        assertTrue("a room's backstop", callOn(false, modeInCall = true, RendererKind.SONOS))
        assertTrue("the web player: Chromium's pause beats the launcher's look at the session", callOn(false, modeInCall = true, RendererKind.SPOTIFY))
        assertFalse("the phone's own player has its audio focus", callOn(false, modeInCall = true, RendererKind.LOCAL))
        assertTrue(me.vibb.music.logic.spotifyInCall(launcherInCall = false, modeInCall = true))
        assertTrue(me.vibb.music.logic.spotifyInCall(launcherInCall = true, modeInCall = false))
        assertFalse(me.vibb.music.logic.spotifyInCall(launcherInCall = false, modeInCall = false))
    }

    @Test
    fun `N5 - a cover tap goes on with a loaded Spotify play only while the library lists it the same way`() {
        val list = spotify(mode = "list")
        assertFalse("the same entry: go on", loadedPlayStale(list, list))
        assertTrue("flipped to a context (a 403 on the playlist)", loadedPlayStale(list, list.copy(spotifyMode = "context")))
        assertTrue("and back", loadedPlayStale(list.copy(spotifyMode = "context"), list))
        assertTrue("another target", loadedPlayStale(list, list.copy(target = "spotify:playlist:FAKEother")))
        assertTrue("another key", loadedPlayStale(list, list.copy(key = "e6b")))
        assertFalse("gone from the library: nothing to compare", loadedPlayStale(list, null))
        assertFalse("a renamed entry goes on", loadedPlayStale(list, list.copy(name = "Ny liste")))
        val rss = entry(2)
        assertFalse("every other source resumes as ever (vibb)", loadedPlayStale(rss, rss.copy(target = "https://example.org/other.xml")))
    }
}
