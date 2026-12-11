package me.vibb.music.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import me.vibb.music.bluetooth.HeadsetLine
import me.vibb.music.bluetooth.HeadsetRow
import me.vibb.music.bluetooth.PhoneRowLine
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.Crossfade
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.border
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.offset
import androidx.annotation.DrawableRes
import me.vibb.music.logic.ControlSlots
import me.vibb.music.logic.TimeRow
import me.vibb.music.logic.shuffleShown
import me.vibb.music.logic.SKIP_BACK_MS
import me.vibb.music.logic.SKIP_FORWARD_MS
import me.vibb.music.logic.skipSeconds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.vibb.music.R
import me.vibb.music.logic.Kind
import me.vibb.music.logic.Repeat
import me.vibb.music.logic.kindOf
import me.vibb.music.model.PlayItem
import me.vibb.music.playback.Output
import me.vibb.music.playback.OutputKind
import me.vibb.music.playback.PlayerHub
import me.vibb.music.playback.RendererState
import me.vibb.music.sonos.Room
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * The player (design 21 §4.2, `Main.dc.html` v12 `onPlayer`): back + entry title, the cover
 * (it shrinks to fit the Jelly Star), the item's marquee title, "Episode|Spor N av M", the seek
 * line, [shuffle] previous / play-pause / next [slot] (v15's compact sizes on a 320 dp phone, [controlRow]),
 * then Liste / Sov / "Spill av på". On a Sonos room, or with Spotify's web player, a quiet line under the entry name
 * says why it isn't playing what we sent it ([rendererState], design 26a §5.2, 26c §5.8); nothing acts on it but the
 * kid. When the item can't play ([cantPlayNotice], 2026-11-09, mockup D) the cover is greyed with the notice on it in
 * the line's place, every button where it was, play greyed only when a tap can't help. No source is named: a Spotify
 * entry's player looks like any other's (design 26c §4.3, step 8) but for Spotify's icon before the title (Spotify's
 * attribution, 26c §7.3, the owner 2026-12-10: [PlayerTitle]).
 */
@Composable
fun PlayerScreen(
    now: NowView,
    /** An item's number in the list's order (a Storytel book's in the series, [playerNumberOf]). */
    numberOf: (PlayItem) -> Int,
    of: Int,
    positionMs: Long,
    sleepMinutes: Int?,
    /** "Til slutten" is set (design 50 §1.2): the bar says "Sov · til slutten". */
    sleepAtEnd: Boolean,
    output: Output,
    rendererState: RendererState?,
    /** The times, or the quiet line while a play is on its way (PLAN "Connecting…", `logic/HandOver.kt` `timeRow`). */
    timeRow: TimeRow,
    onBack: () -> Unit,
    onSeek: (Long) -> Unit,
    onShuffle: () -> Unit,
    /** The repeat button (design 49 §1.2): off -> all -> one. */
    onRepeat: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    /** The skip pair (design 50 §1.1): back ([SKIP_BACK_MS] as a negative step) or on, within the item. */
    onSkipBy: (deltaMs: Long) -> Unit,
    /** An item's heart (design 50 §1.5): set or not, null for none (a context's synthetic item). */
    favourite: (PlayItem) -> Boolean?,
    onFavourite: (PlayItem, Boolean) -> Unit,
    /** A swipe of the episode carousel (design 27): to queue index, in that direction. */
    onSkipTo: (index: Int, forward: Boolean) -> Unit,
    onList: () -> Unit,
    onSleep: () -> Unit,
    onOutput: () -> Unit,
) {
    // design 53 §2.4: the player shows while composed and its activity resumed - a Sonos room without a healthy
    // event socket polls every second meanwhile (PlayerHub.playerShown, read by the session)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> PlayerHub.playerShown.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            PlayerHub.playerShown.value = false
        }
    }
    // design r8 §3: a drag down anywhere is the way back too (the back button, Back and the edge gesture stay); the seek
    // bar and the carousel keep their horizontal drags
    Column(
        Modifier.fillMaxSize().dragDownToClose(onBack).padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val notice = cantPlayNotice(rendererState)
        // what of the notice its cover can hold (CantPlayOverlay measures it); the line comes back when not all of it
        var noticeFit by remember(notice) { mutableStateOf<NoticeFit?>(null) }
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.back, stringResource(R.string.back_library), onBack)
            Column(Modifier.weight(1f).padding(end = 44.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Line(now.entry.name, 15, 800, Palette.sub, Modifier.fillMaxWidth(), center = true)
                // the notice on the cover says it instead: never twice, unless the cover is too small for all of it
                headerLineText(rendererState, notice, noticeFit)?.let { Line(stringResource(it), 12, 700, Palette.sub, Modifier.fillMaxWidth(), center = true) }
            }
        }
        // S10 (2026-11-14): the cover, its title, the seek line and the controls are one group, centred between the
        // header and the bottom bar - on a tall phone what is left goes above and below it, never one hole between
        // the cover and its title. The cover takes what the rest leaves it (a weight that doesn't fill) and grows with
        // the width ([playerArt]).
        Column(
            Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            // The cover, or the episode carousel in its place (design 27 §3); the title and number under
            // it follow the page the carousel is landing on.
            var landing by remember(now.pagerKey) { mutableStateOf<Int?>(null) }
            PlayerArt(now, notice, { noticeFit = it }, Modifier.weight(1f, fill = false).fillMaxWidth(), onSkipTo, onTogglePlay) { landing = it }
            val shown = landing?.let { now.queue.getOrNull(it) }?.takeIf { now.carousel } ?: now.item
            // keyed by entry and item: a favourites queue's pages come from many entries (design r12 §0)
            Crossfade(pageKey(shown), animationSpec = tween(if (animationsOn()) 200 else 0), label = "item") { key ->
                val item = now.queue.firstOrNull { pageKey(it) == key } ?: shown
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(PLAYER_NUMBER_GAP_DP.dp)) {
                    PlayerTitle(if (item == now.item) now.itemTitle else item.title, showsSpotifyIcon(now, item))
                    // design r12 §3.2: "Favoritt N av M" over a favourites queue
                    val numberText = if (now.favourites) R.string.favourite_of else when (kindOf(now.entry)) {
                        Kind.OWN -> R.string.track_of
                        Kind.AUDIOBOOK -> R.string.part_of
                        Kind.PODCAST -> R.string.episode_of
                        Kind.MUSIC -> R.string.track_of
                    }
                    // a Spotify context has no number: Spotify picks the tracks (design 26c §5.9)
                    val heart = favourite(item)
                    // design 50 §1.5: the heart at the end of the "Episode N av M" line, overlaid (code QA 7): the number stays
                    // centred, the line keeps its height, so the cover never moves
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (showsNumber(now)) Line(stringResource(numberText, numberOf(item), of), 13, 700, Palette.sub)
                        heart?.let { on ->
                            HeartButton(on, PLAYER_HEART_DP.dp, PLAYER_HEART_GLYPH_DP.dp, Modifier.align(Alignment.CenterEnd).overlayOnLine()) { onFavourite(item, it) }
                        }
                    }
                }
            }
            val status = when (timeRow) {
                TimeRow.TIMES -> null
                TimeRow.CONNECTING_SPEAKER -> stringResource(R.string.connecting_speaker)
                TimeRow.CONNECTING -> stringResource(R.string.connecting)
            }
            SeekBar(positionMs, now.durationMs, stringResource(R.string.seek), status, onSeek)
            // v12's sizes where they fit, v15's compact ones on a 320 dp phone, the narrow ones below it (S2, reaching into
            // the screen's sides): always round, play centred.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val row = controlRow(maxWidth.value)
                Row(Modifier.bleed(controlBleed(row, maxWidth.value).dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(row.gap.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                    // design 50 §1.1: what resumes gets "15 s tilbake" / "15 s fram" in the side slots; music gets design
                    // 49's shuffle (left) and repeat (right), peach when on - controlSlots decides (49 §1.1); a Spotify artist
                    // context repeat only (Spotify picks)
                    val skips = now.slots == ControlSlots.SKIP
                    if (skips) {
                        SkipButton(R.drawable.player_glyph_replay, skipSeconds(SKIP_BACK_MS), stringResource(R.string.skip_back), row.side.dp) { onSkipBy(-SKIP_BACK_MS) }
                    } else if (shuffleShown(now.entry, onRoom = output.kind == OutputKind.SONOS)) {
                        val state = stringResource(if (now.shuffled) R.string.shuffle_on else R.string.shuffle_off)
                        RoundButton(
                            Icons.shuffle, stringResource(R.string.shuffle), onShuffle, row.side.dp, 20.dp,
                            if (now.shuffled) Palette.peach else Palette.card, if (now.shuffled) Palette.bg else Palette.fg,
                            Modifier.semantics {
                                selected = now.shuffled
                                stateDescription = state
                            },
                        )
                    } else {
                        Spacer(Modifier.requiredSize(row.side.dp))
                    }
                    RoundButton(Icons.previous, stringResource(R.string.previous), onPrevious, row.skip.dp, 24.dp)
                    // greyed when a tap can't help (the notice's own rule), still a button: what a tap does stays the renderer's
                    val off = playOff(notice)
                    val offState = if (off) notice?.let { stringResource(it.title) } else null
                    // greyed, it shows play even while a held retry runs (showsPause)
                    val pause = showsPause(now.playing, notice)
                    RoundButton(
                        if (pause) Icons.pause else Icons.play, stringResource(if (pause) R.string.pause else R.string.play),
                        onTogglePlay, row.play.dp, 32.dp, if (off) Palette.track else Palette.peach, if (off) PLAY_OFF_FG else Palette.bg,
                        if (offState != null) Modifier.semantics { stateDescription = offState } else Modifier,
                    )
                    RoundButton(Icons.next, stringResource(R.string.next), onNext, row.skip.dp, 24.dp)
                    if (skips) {
                        SkipButton(R.drawable.player_glyph_forward_media, skipSeconds(SKIP_FORWARD_MS), stringResource(R.string.skip_forward), row.side.dp) { onSkipBy(SKIP_FORWARD_MS) }
                    } else if (now.canRepeat) {
                        val on = now.repeat != Repeat.OFF
                        val state = stringResource(repeatState(now.repeat))
                        RoundButton(
                            if (now.repeat == Repeat.ONE) Icons.repeatOne else Icons.repeat, stringResource(R.string.repeat), onRepeat,
                            row.side.dp, 20.dp, if (on) Palette.peach else Palette.card, if (on) Palette.bg else Palette.fg,
                            Modifier.semantics {
                                selected = on
                                stateDescription = state
                            },
                        )
                    } else {
                        Spacer(Modifier.requiredSize(row.side.dp))
                    }
                }
            }
        }
        // Liste and Sov are never cut ("Sov · 30 min"); the output's name gives way (the mockup's flex).
        FlexBar(listOf(1f, 1f, 1.2f), shrinks = listOf(false, false, true), gap = 8.dp) {
            BarButton(Icons.list, stringResource(R.string.list), null, Modifier, onClick = onList)
            val sleepLabel = when {
                sleepAtEnd -> stringResource(R.string.sleep_at_end_on)
                sleepMinutes != null -> stringResource(R.string.sleep_on, sleepMinutes)
                else -> stringResource(R.string.sleep)
            }
            BarButton(Icons.moon, sleepLabel, null, Modifier, onClick = onSleep)
            val name = outputName(output)
            val external = output.kind != OutputKind.PHONE
            BarButton(
                outputIcon(output), name, stringResource(R.string.output_label, name), Modifier,
                if (external) Palette.selected else Palette.card, if (external) Palette.peach else Palette.fg, onOutput,
            )
        }
    }
}

/**
 * A side slot's skip button (design 50 §1.1): the Material Symbols `replay`/`forward_media` glyph at 20 dp in the
 * [size] round button, our own [seconds] drawn in its ring at a fixed size - dp, not the font scale's sp, so it always
 * fits the glyph.
 */
@Composable
private fun SkipButton(@DrawableRes glyph: Int, seconds: String, label: String, size: Dp, onClick: () -> Unit) {
    Box(Modifier.requiredSize(size).clip(CircleShape).background(Palette.card).button(label, onClick), contentAlignment = Alignment.Center) {
        Glyph(ImageVector.vectorResource(glyph), SKIP_GLYPH_DP.dp, Palette.fg)
        val number = with(LocalDensity.current) { SKIP_NUMBER_DP.dp.toSp() }
        BasicText(seconds, Modifier.offset(y = SKIP_NUMBER_DROP_DP.dp), style = text(number, 800, Palette.fg))
    }
}

/**
 * The player's heart: its touch target and glyph (dp) - 44 and 22 since the Jelly Star (2026-11-20: "litt større";
 * the list keeps its 40 and 18).
 */
const val PLAYER_HEART_DP = 44
const val PLAYER_HEART_GLYPH_DP = 22

/**
 * The gap between the item's title and its "Episode N av M" line (dp): 8, not 2 (the Jelly Star, 2026-11-20: the number
 * and the heart sat squeezed under the title). On a 320 dp phone the cover gives those 6 dp (it takes what the group
 * leaves); on a tall one the group's centring does.
 */
const val PLAYER_NUMBER_GAP_DP = 8

/**
 * Spotify's icon before a Spotify item's title (design 26c §7.3, the owner's pick of 2026-12-10): the Branding
 * Guidelines' smallest digital icon, 21 px (21 dp is never less), and its clear space, half its height, rounded up.
 */
const val PLAYER_SPOTIFY_ICON_DP = 21
const val PLAYER_SPOTIFY_CLEAR_DP = 11

/**
 * The item's title, 20/800 white, scrolling when long; [spotify]: Spotify's white icon before it, centred on the line
 * with its clear space, not a button ([showsSpotifyIcon]). The pair is centred; a long title scrolls in what is left.
 */
@Composable
private fun PlayerTitle(title: String, spotify: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (spotify) {
            Image(painterResource(R.drawable.player_spotify_icon), stringResource(R.string.player_spotify_icon), Modifier.requiredSize(PLAYER_SPOTIFY_ICON_DP.dp))
            Spacer(Modifier.width(PLAYER_SPOTIFY_CLEAR_DP.dp))
        }
        Line(title, 20, 800, Palette.white, Modifier.weight(1f, fill = false).basicMarquee(iterations = Int.MAX_VALUE))
    }
}

/** The skip glyph (dp), its number's fixed size and how far below the button's centre the ring's centre is (dp). */
const val SKIP_GLYPH_DP = 20
const val SKIP_NUMBER_DP = 7
const val SKIP_NUMBER_DROP_DP = 1

/** S2: the content is measured [side] wider on each side than its room and placed centred on it, reaching into the
 * screen's side padding (the narrow control row, [controlBleed]); the layout keeps its room's width. */
private fun Modifier.bleed(side: Dp): Modifier = if (side <= 0.dp) this else layout { measurable, constraints ->
    val extra = 2 * side.roundToPx()
    val placeable = measurable.measure(constraints.copy(minWidth = constraints.minWidth + extra, maxWidth = constraints.maxWidth + extra))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
}

/**
 * A row of [weights] sharing the width, each child at least as wide as its content unless it
 * [shrinks] ([barWidths]: the one shrinking slot, the output, takes the rest when its name is cut), [gap] apart; as
 * tall as the tallest child.
 */
@Composable
private fun FlexBar(weights: List<Float>, shrinks: List<Boolean>, gap: Dp, content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val available = (constraints.maxWidth - gapPx * (measurables.size - 1)).coerceAtLeast(0)
        val own = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        // S7: the shrinking slot keeps its whole name while the others' content leaves room for it; a name cut anyway
        // takes all the rest once the others have theirs (2026-11-20, barWidths)
        val widths = barWidths(available, weights, own, shrinks.indexOf(true), BAR_AIR_DP.dp.roundToPx(), BAR_OUTPUT_FLOOR_DP.dp.roundToPx())
        val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints.fixedWidth(widths[i])) }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(constraints.maxWidth, height) {
            var x = 0
            for (p in placeables) {
                p.placeRelative(x, (height - p.height) / 2)
                x += p.width + gapPx
            }
        }
    }
}

@Composable
private fun BarButton(
    icon: ImageVector,
    label: String,
    description: String?,
    modifier: Modifier,
    bg: Color = Palette.card,
    fg: Color = Palette.fg,
    onClick: () -> Unit,
) {
    Row(
        modifier.height(48.dp).clip(RoundedCornerShape(16.dp)).background(bg).button(description ?: label, onClick).padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, 20.dp, fg)
        Line(label, 14, 800, fg)
    }
}

fun outputIcon(output: Output): ImageVector = when (output.kind) {
    OutputKind.PHONE -> Icons.speaker
    OutputKind.SONOS -> Icons.roomSpeaker
    OutputKind.BLUETOOTH, OutputKind.WIRED -> Icons.headphones
}

/** The repeat button's state for TalkBack (design 49 §1.2). */
fun repeatState(repeat: Repeat): Int = when (repeat) {
    Repeat.OFF -> R.string.repeat_off
    Repeat.ALL -> R.string.repeat_all
    Repeat.ONE -> R.string.repeat_one
}

/** The player's one line for a renderer that isn't playing what we sent it (design 26a §5.2; Spotify's, 26c §5.8). */
fun rendererStateText(state: RendererState): Int = when (state) {
    RendererState.GROUPED_AWAY -> R.string.renderer_grouped_away
    RendererState.TAKEN_OVER -> R.string.renderer_taken_over
    RendererState.LOST_SESSION -> R.string.renderer_lost_session
    RendererState.UNREACHABLE -> R.string.renderer_unreachable
    RendererState.SPOTIFY_NEEDS_WIFI -> R.string.renderer_spotify_needs_wifi
    RendererState.SPOTIFY_NEEDS_INTERNET -> R.string.renderer_spotify_needs_internet
    RendererState.SPOTIFY_UNAVAILABLE -> R.string.renderer_spotify_unavailable
    RendererState.SPOTIFY_ASK_ADULT -> R.string.renderer_spotify_ask_adult
    RendererState.SPOTIFY_NOT_ON_PHONE -> R.string.renderer_spotify_not_on_phone
    RendererState.SPOTIFY_ELSEWHERE -> R.string.renderer_spotify_elsewhere
    RendererState.SPOTIFY_STOPPED -> R.string.renderer_spotify_stopped
    RendererState.SPOTIFY_NO_LISTENING_TIME -> R.string.renderer_spotify_no_listening_time
}

@Composable
fun outputName(output: Output): String = when (output.kind) {
    OutputKind.PHONE -> stringResource(R.string.output_phone)
    OutputKind.BLUETOOTH -> output.name ?: stringResource(R.string.output_bluetooth)
    OutputKind.WIRED -> output.name ?: stringResource(R.string.output_wired)
    OutputKind.SONOS -> output.name ?: stringResource(R.string.output_sonos)
}

/**
 * "Sov om": 15 / 30 / 45 min / Av, and "Til slutten" (design 50 §1.2) as a full-width row under them - only for an
 * item with a duration ([offerAtEnd]; live, or a context before its first state, has none).
 */
@Composable
fun SleepSheet(current: Int?, atEnd: Boolean, offerAtEnd: Boolean, onPick: (Int) -> Unit, onAtEnd: () -> Unit, onDismiss: () -> Unit) {
    Sheet(stringResource(R.string.sleep_title), onDismiss, 12.dp) {
        val options = listOf(15, 30, 45, 0)
        for (row in options.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (m in row) {
                    val on = !atEnd && (current ?: 0) == m
                    SleepOption(if (m == 0) stringResource(R.string.sleep_off) else stringResource(R.string.minutes, m), on, Modifier.weight(1f)) { onPick(m) }
                }
            }
        }
        if (offerAtEnd || atEnd) SleepOption(stringResource(R.string.sleep_at_end), atEnd, Modifier.fillMaxWidth(), onAtEnd)
    }
}

@Composable
private fun SleepOption(label: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(52.dp).clip(RoundedCornerShape(16.dp)).background(if (on) Palette.peach else Palette.track)
            .semantics { selected = on }.button(null, onClick),
        contentAlignment = Alignment.Center,
    ) {
        Line(label, 16, 800, if (on) Palette.bg else Palette.fg)
    }
}

/**
 * "Spill av på" (design 26a §5.1, design 52 decision 3): the phone and the routed Bluetooth or wired outputs, the
 * paired headsets not routed now ("Koble til" / "Bytt til" / "Kobler til…" / "Fikk ikke kontakt med <name> - er den
 * på?"; a tap there keeps the sheet open), then the Sonos rooms (a group is one row, "Kjøkken + Stua"; "Sonos · svarer
 * ikke" while nobody answered), then "Se etter høyttalere" ("Søker etter høyttalere…" while a round runs). Opening it
 * asks for one topology refresh and opens the A2DP proxy ([onOpen]); leaving it closes the proxy ([onClose]); picking
 * a room is a play on it. The rows scroll when they are taller than the sheet's room.
 *
 * Design 53 §2.7, §2.12 (the approved sketch, no hint lines): [items] are [outputSheetItems] with the rooms as
 * `groupSheet` decided them - our group's block (its "Begge"/"Alle" slider, a line per member with its "−" and its
 * own quieter slider), a "+" on every other allowed row ([onJoin]; a tap on the row itself still switches there),
 * the Spinner in a button's place while its verb settles, the no-contact line after one that got no answer.
 */
@Composable
fun OutputSheet(
    items: List<SheetItem>,
    scanning: Boolean,
    current: Output,
    phoneLine: PhoneRowLine?,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onPick: (Output) -> Unit,
    onHeadset: (HeadsetRow) -> Unit,
    onRescan: () -> Unit,
    onJoin: (Room) -> Unit,
    onLeave: (String) -> Unit,
    onVolume: (uid: String, group: Boolean, volume: Int, done: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    DisposableEffect(Unit) {
        onOpen()
        onDispose(onClose)
    }
    Sheet(stringResource(R.string.output), onDismiss, 8.dp) {
        val maxHeight = (LocalConfiguration.current.screenHeightDp * OUTPUT_SHEET_MAX_SHARE).dp
        Column(
            Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (item in items) {
                when (item) {
                    is SheetItem.Out -> {
                        val o = item.output
                        val sub = when (o.kind) {
                            // the web player's sound can't move here now (2026-11-20, R1): the row says what would
                            OutputKind.PHONE -> when (phoneLine) {
                                PhoneRowLine.UNPLUG -> R.string.output_phone_unplug
                                PhoneRowLine.TURN_OFF -> R.string.output_phone_turn_off
                                null -> R.string.output_phone_sub
                            }
                            OutputKind.BLUETOOTH -> R.string.output_bluetooth_sub
                            OutputKind.WIRED -> R.string.output_wired_sub
                            OutputKind.SONOS -> R.string.output_sonos
                        }
                        val glyph = when (o.kind) {
                            OutputKind.PHONE -> Icons.speakerSmall
                            OutputKind.SONOS -> Icons.roomSpeaker
                            OutputKind.BLUETOOTH, OutputKind.WIRED -> Icons.headphones
                        }
                        SheetRow(glyph, outputName(o), stringResource(sub), o.key == current.key) { onPick(o) }
                    }
                    is SheetItem.Headset -> {
                        val h = item.row
                        val name = h.name ?: stringResource(R.string.output_bluetooth)
                        val line = headsetLineText(h.line)
                        val sub = if (h.line == HeadsetLine.NO_CONTACT) stringResource(line, name) else stringResource(line)
                        SheetRow(Icons.headphones, name, sub, selected = false, subtitleLines = 2) { onHeadset(h) }
                    }
                    is SheetItem.Speaker -> {
                        val r = item.room
                        val o = Output(Output.sonosKey(r.uid), OutputKind.SONOS, r.label)
                        val line = roomLineText(item.line)
                        val sub = if (item.line == RoomLine.NO_CONTACT) stringResource(line, r.label) else stringResource(line)
                        val trailing: (@Composable () -> Unit)? = when (item.join) {
                            GroupMark.NONE -> null
                            GroupMark.PENDING -> ({ GroupPending() })
                            GroupMark.BUTTON -> ({ GroupButton(Icons.add, stringResource(R.string.room_join, r.label), Palette.peach.copy(alpha = 0.6f), Palette.peach) { onJoin(r) } })
                        }
                        SheetRow(
                            if (r.names.size >= 2) Icons.roomGroup else Icons.roomSpeaker, r.label, sub, item.selected,
                            subtitleLines = if (item.line == RoomLine.NO_CONTACT) 2 else 1, trailing = trailing,
                        ) { onPick(o) }
                    }
                    is SheetItem.Group -> GroupBlock(item, onPick = { onPick(Output(Output.sonosKey(item.room.uid), OutputKind.SONOS, item.room.label)) }, onLeave, onVolume)
                    SheetItem.Rescan -> if (scanning) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) { Spinner(20.dp, Palette.sub) }
                            Line(stringResource(R.string.rooms_scanning), 15, 800, Palette.sub, Modifier.weight(1f))
                        }
                    } else {
                        SheetRow(Icons.search, stringResource(R.string.rooms_rescan), null, selected = false, onClick = onRescan)
                    }
                }
            }
        }
        Spacer(Modifier.width(0.dp))
    }
}

/** The output sheet's rows take at most this share of the screen's height, then scroll (design 52: more rows). */
const val OUTPUT_SHEET_MAX_SHARE = 0.7f

/**
 * One row of the sheet: the 34 dp glyph disc, the title and its line, the check when [selected]; [trailing] (design 53
 * §2.7: a row's 48 dp "+" or its Spinner) sits at the row's end with [SHEET_BUTTON_END_DP] of padding.
 */
@Composable
private fun SheetRow(
    glyph: ImageVector,
    title: String,
    subtitle: String?,
    selected: Boolean,
    subtitleLines: Int = 1,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(16.dp)).background(if (selected) Palette.selected else Palette.sheetRow)
            .semantics { this.selected = selected }.button(null, onClick)
            .padding(start = SHEET_ROW_PAD_DP.dp, end = if (trailing != null) SHEET_BUTTON_END_DP.dp else SHEET_ROW_PAD_DP.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SHEET_ROW_GAP_DP.dp),
    ) {
        Box(Modifier.size(SHEET_DISC_DP.dp).clip(CircleShape).background(if (selected) Palette.peach else Palette.track), contentAlignment = Alignment.Center) {
            Glyph(glyph, 18.dp, if (selected) Palette.bg else Palette.fg)
        }
        Column(Modifier.weight(1f)) {
            Line(title, 15, 800, Palette.white)
            subtitle?.let { Line(it, 12, 700, Palette.sub, maxLines = subtitleLines) }
        }
        if (selected) Glyph(Icons.check, 22.dp, Palette.peach)
        trailing?.invoke()
    }
}

/** A row's "+" or a member's "−" (design 53 §2.7): a 48 dp round outline, its glyph, its words for TalkBack. */
@Composable
private fun GroupButton(icon: ImageVector, label: String, ring: Color, tint: Color, onClick: () -> Unit) {
    Box(
        Modifier.requiredSize(GROUP_BUTTON_DP.dp).clip(CircleShape).border(1.5.dp, ring, CircleShape).button(label, onClick),
        contentAlignment = Alignment.Center,
    ) { Glyph(icon, 20.dp, tint) }
}

/** A "+" or "−" that went out and the topology doesn't show yet: the Spinner in the button's place. */
@Composable
private fun GroupPending() {
    Box(Modifier.requiredSize(GROUP_BUTTON_DP.dp), contentAlignment = Alignment.Center) { Spinner(20.dp, Palette.sub) }
}

/**
 * Our group's block (design 53 §2.7, §2.12; the sketch's boards 2 and 4): the selected title row (a tap is today's
 * pick of our own row), the "Begge"/"Alle" slider moving every room, then one line per member, coordinator first -
 * indented under the title, a 1 dp divider, the name at 15/700 (not a button) with its "−", and under it the room's
 * own quieter slider. A volume not read yet shows no slider.
 */
@Composable
private fun GroupBlock(g: SheetItem.Group, onPick: () -> Unit, onLeave: (String) -> Unit, onVolume: (uid: String, group: Boolean, volume: Int, done: Boolean) -> Unit) {
    val two = g.members.size == 2
    val playingLine = if (two) stringResource(R.string.group_playing_both) else stringResource(R.string.group_playing_all, g.members.size)
    val indent = (SHEET_ROW_PAD_DP + GROUP_INDENT_DP).dp
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.selected).padding(bottom = 6.dp)) {
        SheetRow(Icons.roomGroup, g.room.label, if (g.playing) playingLine else stringResource(R.string.output_sonos), selected = true, onClick = onPick)
        g.volume?.let { v ->
            Row(Modifier.fillMaxWidth().padding(start = indent, end = SHEET_ROW_PAD_DP.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GROUP_SLIDER_GAP_DP.dp)) {
                Line(stringResource(if (two) R.string.group_volume_both else R.string.group_volume_all), 13, 700, Palette.sub, Modifier.width(GROUP_VOLUME_LABEL_DP.dp))
                VolumeSlider(v, Palette.peach, stringResource(if (two) R.string.group_volume_cd_both else R.string.group_volume_cd_all), Modifier.weight(1f)) { volume, done ->
                    onVolume(g.room.uid, true, volume, done)
                }
            }
        }
        for (m in g.members) {
            Box(Modifier.padding(start = indent).fillMaxWidth().height(1.dp).background(Palette.fg.copy(alpha = 0.12f)))
            Row(
                Modifier.fillMaxWidth().heightIn(min = GROUP_BUTTON_DP.dp).padding(start = indent, end = SHEET_BUTTON_END_DP.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SHEET_ROW_GAP_DP.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Line(m.name, 15, 700, Palette.white)
                    if (m.failed) Line(stringResource(R.string.room_no_contact, m.name), 12, 700, Palette.sub, maxLines = 2)
                }
                when (m.leave) {
                    GroupMark.PENDING -> GroupPending()
                    GroupMark.BUTTON -> GroupButton(Icons.remove, stringResource(R.string.room_leave, m.name), Palette.dot, Palette.fg) { onLeave(m.uid) }
                    GroupMark.NONE -> Unit
                }
            }
            m.volume?.let { v ->
                Row(
                    Modifier.fillMaxWidth().padding(start = indent, end = SHEET_ROW_PAD_DP.dp).alpha(0.9f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(GROUP_SLIDER_GAP_DP.dp),
                ) {
                    Glyph(Icons.volume, GROUP_SLIDER_GLYPH_DP.dp, Palette.fg)
                    VolumeSlider(v, Palette.peach.copy(alpha = 0.75f), stringResource(R.string.room_volume_cd, m.name), Modifier.weight(1f)) { volume, done ->
                        onVolume(m.uid, false, volume, done)
                    }
                }
            }
        }
    }
}

/** A turning arc (Compose foundation has no progress indicator; no Material here). */
@Composable
private fun Spinner(size: Dp, color: Color) {
    val turn by rememberInfiniteTransition(label = "spinner").animateFloat(
        0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "turn",
    )
    Canvas(Modifier.size(size).rotate(turn)) {
        drawArc(color, 0f, 270f, useCenter = false, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
    }
}
