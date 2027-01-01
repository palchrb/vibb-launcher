package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.appdisplay.readWantedLogosBody
import com.kidslauncher.mdm.appdisplay.wantedLogosOf
import com.kidslauncher.mdm.appdisplay.withLogos
import com.kidslauncher.mdm.badges.BadgeStore
import com.kidslauncher.mdm.calls.ContactPhotos
import com.kidslauncher.mdm.ui.LauncherLocales
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.calls.CallPolicyStore
import com.kidslauncher.mdm.calls.managed
import com.kidslauncher.mdm.calls.CallStateReport
import com.kidslauncher.mdm.calls.callPrefsUpdate
import com.kidslauncher.mdm.notifyAppInstallResult
import com.kidslauncher.mdm.notifyAppInstalling
import com.kidslauncher.mdm.server.dto.InstallProgressReport
import com.kidslauncher.mdm.server.dto.InstalledApp
import com.kidslauncher.mdm.server.dto.withInstallState
import com.kidslauncher.mdm.server.dto.KidLock
import com.kidslauncher.mdm.server.dto.LocationReport
import com.kidslauncher.mdm.server.dto.PendingCommand
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.StatusReportRequest
import com.kidslauncher.mdm.server.dto.TrackedAppUpdate
import com.kidslauncher.mdm.places.WifiPlaces
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.calls.OngoingCalls
import com.kidslauncher.mdm.server.dto.LocationPolicy
import com.kidslauncher.mdm.timerules.TimeRulesRuntime
import com.kidslauncher.mdm.zones.FreshKind
import com.kidslauncher.mdm.zones.Heartbeat
import com.kidslauncher.mdm.zones.MotionGate
import com.kidslauncher.mdm.zones.QueuedFix
import com.kidslauncher.mdm.zones.ZoneWatch
import com.kidslauncher.mdm.zones.extraLocations
import com.kidslauncher.mdm.zones.Motion
import com.kidslauncher.mdm.zones.freshOwnFix
import com.kidslauncher.mdm.zones.heartbeatDue
import com.kidslauncher.mdm.zones.fixMoving
import com.kidslauncher.mdm.zones.motionContradiction
import com.kidslauncher.mdm.zones.placeAgainst
import com.kidslauncher.mdm.zones.capTryResends
import com.kidslauncher.mdm.zones.d7Applies
import com.kidslauncher.mdm.zones.reportStill
import com.kidslauncher.mdm.zones.stillVouched
import com.kidslauncher.mdm.zones.stillCapFailsAfter
import com.kidslauncher.mdm.zones.syncLocationAction
import com.kidslauncher.mdm.zones.toQueued
import com.kidslauncher.mdm.zones.trustedTimeMs
import com.kidslauncher.mdm.zones.toReport
import com.kidslauncher.mdm.zones.withFixCheck
import com.kidslauncher.mdm.timerules.key
import com.kidslauncher.mdm.ui.LockActivity
import com.kidslauncher.mdm.play.PlayRuntime
import com.kidslauncher.mdm.play.catalogUpdateBlockedByPlay
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val LOG_TAG = "MdmSyncWorker"

// CommandListenerService's periodic timer, its SSE push-nudge handler, and the Settings screen's
// "Sync now" button each independently call performMdmSync with no coordination between them -
// confirmed live that two overlapping calls processing the same pending tracked-app update (most
// often the launcher's own self-update, which is in every device's batch whenever a new build's
// published) race on the shared per-app cache file: one call's AppInstallReceiver cleanup (delete
// on failure) can delete the file a second, still-in-flight call just wrote, or corrupt it
// mid-write - producing exactly the INSTALL_PARSE_FAILED_NO_CERTIFICATES / FileNotFoundException
// failures seen in logcat. withLock (not tryLock-and-skip) so a sync that lands while another's
// already running queues and still completes, rather than silently no-oping - the trade-off is an
// occasional redundant back-to-back sync when two triggers land close together, which is cheap
// compared to a corrupted install.
private val syncMutex = Mutex()

/**
 * Combined heartbeat + policy sync: policy fetch/cache/evaluate, app allowlist + kiosk
 * enforcement, best-effort status report. Shared by [CommandListenerService]'s periodic timer
 * and push-nudge handling, and the Settings screen's "Sync now" dev action, so all three go
 * through the exact same logic.
 *
 * Returns true only if the server was actually reached this cycle (a fresh policy fetch
 * succeeded) - every sub-step below (status report, update check) already fails silently and
 * falls back to cached state on its own, so this is the one signal that reflects whether real
 * network contact happened, for callers like the "Sync now" button that want to tell the user
 * the truth about whether it worked.
 */
suspend fun performMdmSync(context: Context): Boolean = syncMutex.withLock {
    // Design 98 §2.2: a Flymodus route's window left open by a process death or reboot is put back first.
    com.kidslauncher.mdm.assistant.AirplaneRoute.putBackIfMarked(context)
    // Design 122: the same for a Bluetooth pairing window.
    BtPairingWindow.putBackIfMarked(context)
    val mdm = LauncherPreferences.mdm()
    val serverUrl = mdm.serverUrl()
    // Design 129 §2.1: the bearer, or the adopted hardware key signing beside it.
    val credential = DeviceCredentials.current(context)
    if (serverUrl.isNullOrBlank() || credential == null) {
        // Design 95 code QA L3: not enrolled - no kept policy body (its PIN hashes) stays behind.
        PolicyEtagStore.of(context).drop()
        return false
    }

    // The embedded tailnet connection (see CLAUDE.md) is kicked off eagerly from
    // Application.onCreate() - this is a retry-until-connected backstop for whenever that hasn't
    // succeeded yet (no auth key configured at startup, transient failure, ...), so createMdmApi
    // below can pick up TsnetClient's SOCKS5 proxy. No-ops if already connected or no key is set.
    TsnetClient.connectFromPreferences(context)
    // Design 38 (QA N1): the shutdown's prepared client follows the base URL, the token and the proxy.
    PowerEvents.prepare(context)
    // The satellite time, when a fix gave one: an anchor for the decisions' clock (the server's answers below are another).
    TrustedClock.readGnss(context)

    // Design 76: the sync judges its answers by the path its client was built for (R-5).
    var apiPath = serverPathNow(serverUrl)
    var api = createMdmApi(serverUrl, credential, path = apiPath)
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)

    val cached = cachedPolicy()
    // A lost or cut-short preferences file never reads as a new phone: the witness counts as applied.
    val policyEverApplied = everManaged(mdm.policyEverApplied(), EnrolmentWitness.policyApplied(context))
    // Gate rc.4 finding 2: the witnessed server as it was before this sync (an accepted policy rewrites its address).
    val witnessEnrolledBefore = EnrolmentWitness.enrolled(context)
    val witnessUrlBefore = EnrolmentWitness.serverUrl(context)

    // Only a fresh policy that decodes and passes judgeFresh is acted on - see PolicyGate.kt.
    // Everything in the `freshPolicy != null` block (cache, PIN hash, commands, uninstalls) is
    // skipped for a rejected or undecodable one, exactly as if the server were unreachable.
    var freshPolicy: PolicyResponse? = null
    // The command this sync ran (not one delivered again that ran before - security review L12).
    var ranCommand: PendingCommand? = null
    // Design 76: the policy response's own handshake (`null` without TLS) - the certificate check's flag and `seen`.
    var policyHandshake: okhttp3.Handshake? = null
    // Design 95 §3.5: the raw body kept for this build, server and token (null: none, and the GET goes without
    // `If-None-Match`); a 304 hands it back as if it had just arrived, a 200 is kept below once accepted.
    val etags = PolicyEtagStore.of(context)
    val owner = PolicyOwner.of(BuildConfig.VERSION_CODE, serverUrl, credential.ownerId)
    var served: ServedPolicy? = null
    // Design 98 §4.4.4: the parent code's pauses go before the policy GET, so this sync's policy carries them.
    try {
        com.kidslauncher.mdm.timerules.PhonePauses.upload(context, api)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Rule pause upload failed: ${e.javaClass.simpleName}")
    }
    // Design 114 §4.4: the flow's ticks go before the policy GET too, so this sync's policy carries them.
    try {
        com.kidslauncher.mdm.setup.SetupTicks.upload(context, api)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Setup tick upload failed: ${e.javaClass.simpleName}")
    }
    val policyGetStartedMs = System.currentTimeMillis()
    val freshOutcome = when (val fetched = fetchPolicy(api, etags, owner, { served = it }) { policyHandshake = it.handshake }) {
        null -> FreshOutcome.UNREACHABLE
        is FreshDecode.Failed -> if (fetched === POLICY_SERVER_ERROR) FreshOutcome.SERVER_ERROR else {
            Log.w(LOG_TAG, "Server policy doesn't decode, keeping the current one: ${fetched.error}")
            etags.drop()
            FreshOutcome.DECODE_FAILED
        }
        is FreshDecode.Ok -> when (
            judgeFresh(fetched.policy, cached, policyEverApplied, mdm.callsManagedLast(), mdm.timePolicySeen(), mdm.channelModesSeen())
        ) {
            FreshVerdict.REJECT_SUSPECT -> {
                Log.w(LOG_TAG, "Ignoring a server policy without an allowlist, call_policy, time_policy or channel modes on a managed phone")
                etags.drop()
                FreshOutcome.REJECTED_SUSPECT
            }
            FreshVerdict.ACCEPT -> {
                // Design 24b §2: the parent PIN's hash goes into the vault; nothing caches it.
                freshPolicy = ParentPin.acceptPolicy(context, fetched.policy)
                FreshOutcome.ACCEPTED
            }
        }
    }

    // Design 154 code QA H1: HeliBoard's uninstall waits until after the apply below.
    var uninstallsAfterApply: List<String> = emptyList()
    if (freshPolicy != null) {
        storeAcceptedPolicy(context, freshPolicy)
        // Gate rc.4 finding 2: a policy the witnessed server gave the adopted key is the enrolment, back.
        val keySigned = credential is DeviceCredential.Key
        if (com.kidslauncher.mdm.setup.enrolmentRestoredBySync(mdm.enrolled(), keySigned, witnessEnrolledBefore, serverUrl, witnessUrlBefore)) {
            restoreEnrolled()
        }
        // Design 129 §5.5: the policy's `device_key` only nudges the registration flow, which asks step 1 itself.
        KeyRegistration.nudge(context, freshPolicy.deviceKey)
        // Design 98 §4.4.4: the parent code's pauses read this policy (an ack, or ended in the PWA after the ack).
        com.kidslauncher.mdm.timerules.PhonePauses.policyAccepted(context, freshPolicy.timePolicy, policyGetStartedMs)
        com.kidslauncher.mdm.setup.SetupTicks.policyAccepted(context, freshPolicy.setup)
        // Design 125 A9: the Apple lookup's switch - off drops the Apple rows, on ends a 409's wait.
        com.kidslauncher.mdm.places.WifiPlaces.policyAccepted(context, com.kidslauncher.mdm.places.wifiLookupOn(freshPolicy))
        // Design 108 §2.3, §5.5: app push's reconcile (`regs` by the request's start, the race rule), the origin's
        // rewrite, the queued DELETEs, then a pull while UP is on - on UP's own executor, never blocking the sync.
        com.kidslauncher.mdm.push.up.UpRuntime.policyAccepted(context, freshPolicy, policyGetStartedMs)
        // Design 95 §3.5: an accepted 200 is kept with its ETag (a 304's body is the kept one already); one with a
        // command is not (its Child PIN stays out of storage, design 59 §1), nor one without an ETag.
        when (val step = keptBodyStep(served, freshPolicy)) {
            is KeptBodyStep.Keep -> etags.keep(owner, step.etag, step.body)
            KeptBodyStep.Drop -> etags.drop()
            KeptBodyStep.Leave -> Unit
        }
        // Design 76 D2: the certificate check's flag - from this fresh policy over its own connection only, never from
        // the cache (R-5): on only through the built-in set, off only through it or the tailnet.
        val pinnedBefore = ServerPinStore.enforce(context)
        ServerPinStore.setEnforce(
            context,
            nextFlag(ServerPinStore.enforce(context), enforceOf(freshPolicy.serverTls), pinConnection(apiPath, policyHandshake)),
        )
        // Code QA H-1: the server's tailnet recovery address, by the same connection rule.
        ServerPinStore.setRecovery(
            context,
            nextRecovery(ServerPinStore.recovery(context), freshPolicy.serverTls, pinConnection(apiPath, policyHandshake)),
        )
        // The shutdown's prepared client follows the flag at once, not at the next sync (code QA nit).
        if (ServerPinStore.enforce(context) != pinnedBefore) PowerEvents.prepare(context)
        // The call services read the rules from memory, never per call.
        CallPolicyStore.refresh(context)
        // Design 77 D16: the parent's deletions first, then expiry, then the held messages the new rules let in.
        com.kidslauncher.mdm.sms.SmsRuntime.policyAccepted(context, freshPolicy.callPolicy?.smsHeldDrop.orEmpty())
        // Design 77 §14: the kid's contact requests the parent answered (the contact arrived, or "Ikke lagt til").
        com.kidslauncher.mdm.calls.ContactRequests.policyAccepted(context, freshPolicy.callPolicy)
        // The parent's language choice, switched when Home is next in front (LauncherLocales).
        LauncherLocales.remember(context, freshPolicy.launcherUi)
        // The parent's app names and icons (design 14): a change re-renders Home and the drawer.
        com.kidslauncher.mdm.appdisplay.AppDisplay.refresh(context)
        // The lock's glance page (design 25): which apps' messages it shows, and whether with text.
        com.kidslauncher.mdm.badges.GlanceStore.refreshPolicy(freshPolicy.lockGlance, fresh = true)
        // Dagen (design 69): the rules and the calendars' settings apply to the shown day at once.
        com.kidslauncher.mdm.calendar.CalendarStore.policyChanged()
        // Design 162 D8: the parents' notes - an open glance or Kalender draws the new ones.
        com.kidslauncher.mdm.notes.ParentNotesStore.policyChanged()
        // Round 7 §3: the parent's "Wake the screen for a notification" (memory, read by the lock) - and design 82 W3's
        // "Buzz for a notification" with it.
        com.kidslauncher.mdm.lock.PinLockRuntime.noticeWakeSwitch(freshPolicy.launcherUi)
        // Real server contact just succeeded - the offline override's whole job (bridging the gap
        // until the device can hear from the server again) is done, so let real policy reassert
        // immediately rather than waiting out the rest of its time window.
        OfflineOverride.clear()
        // The provider and the parent's own servers were committed with the policy
        // (storeAcceptedPolicy); the running VPN takes the servers from memory (design 36 §5.1).
        DnsFilterEngine.setCustomUpstream(customUpstreamFrom(freshPolicy.dnsUpstream))
        // The blocked-domain log is a per-phone opt-in (off by default, cleanup 2026-10-06): off
        // also drops whatever is still queued.
        BlockedEventLog.setEnabled(context, freshPolicy.dnsLogEnabled)
        // Only actually re-fetches the (potentially 100k+ domain) full list if the version token
        // changed - see DnsFilterEngine's doc comment.
        // Spotify's hosts pass the filter while this phone plays Spotify (design 26c §6.2); the
        // version above moves with the binding, so the delivered list follows too.
        DnsFilterEngine.setSpotify(com.kidslauncher.mdm.music.musicSpotify(freshPolicy.music))
        DnsFilterEngine.refreshIfNeeded(context, api, freshPolicy.dnsFilterVersion)
        // Only ever dispatched off a genuinely fresh fetch, never the cached fallback below - the
        // cached policy blob can still hold a `pendingCommand` from a past cycle that's already
        // been delivered and consumed server-side, and replaying it from cache while offline would
        // re-run an old command (harmless for ring, not for lock/wipe).
        ranCommand = dispatchPendingCommand(context, api, dpm, admin, freshPolicy.pendingCommand, freshPolicy.kidLock)
        // S-L10's fix round (nit 1): after Leave Tailnet no call of this sync goes through the closed proxy - the
        // client is built again, on the direct path.
        if (ranCommand?.command == LEAVE_TAILNET_COMMAND) {
            apiPath = serverPathNow(serverUrl)
            api = createMdmApi(serverUrl, credential, path = apiPath)
        }
        // Design 72: the calendar links whose set moved, written into their own local calendars (never throws) -
        // after the command, so a lock or locate never waits behind a first apply (QA L6), before the report.
        // Design 72b: the kid's own events handed over for the marked CalDAV calendar first (never throws), so the
        // feeds' skip set has what was just posted.
        com.kidslauncher.mdm.calendar.KidCaldavSync.syncIfNeeded(context, api, freshPolicy.calendar)
        com.kidslauncher.mdm.calendar.CalendarFeeds.refreshIfNeeded(context, api, freshPolicy.calendar)
        // Design 59 §1: `set_kid_pin`'s Child PIN goes no further than its command - the policy
        // applied and held in memory from here on has none, like the cached one.
        freshPolicy = cacheablePolicy(freshPolicy)
        // Same "only off a genuinely fresh fetch" reasoning as the pending-command dispatch above -
        // the server clears an entry once a status report confirms the package is gone, so acting
        // on a stale cached list while offline would just be redundant, not actively harmful, but
        // there's no reason to.
        // Design 154 code QA H1: HeliBoard only after the apply, whose keyboard pass writes the phone's own keyboard while
        // HeliBoard is still the default (else Android picks one first - Voice Typing, listening).
        val (afterApply, now) = freshPolicy.packagesToUninstall.partition { com.kidslauncher.mdm.keyboard.uninstallAfterApply(it) }
        now.forEach { AppInstaller.uninstallSilently(context, it) }
        uninstallsAfterApply = afterApply
    }

    val overrideActive = OfflineOverride.isActive() || RestrictionsPause.isActive()
    val decision = choosePolicy(freshPolicy, cached, policyEverApplied, lastEnforcedPlan())
    if (decision is PolicyToApply.Fallback) {
        Log.w(LOG_TAG, "No usable cached policy - enforcing the last-enforced plan")
    }
    val lock = TimeRulesRuntime.currentLock(context, decision.policy, overrideActive)
    val reason = lock.reason
    val previousReason = mdm.lockReason()
    mdm.lockReason(reason)
    mdm.lockKey(lock.key())
    // Derives the same lock from the same policy and suspends apps while it's on.
    AppEnforcer.apply(context, decision, fromSync = true)
    uninstallsAfterApply.forEach { AppInstaller.uninstallSilently(context, it) }
    // Design 64 step 2: the zone watch follows the enforced policy - the fences at the first sync of
    // every process and on every change of the zones, the passive feed and the motion sensor while
    // Regularly. The pause changes nothing (decision 12). Never throws.
    ZoneWatch.apply(context, decision.policy)
    // The CONFIG_LOCATION switch (Find my device) keeps Location on, whatever else (P-L2).
    val hardeningForcesOn = hardeningPlan(
        decision.policy?.hardening,
        hardeningManaged(decision.policy?.allowlist, CallPolicyStore.state.managed),
    ).forceLocationOn
    // Design 167 D10, D11: Følg's service follows the accepted policy, right after the zone watch and before the
    // location step; with no session live, Location goes back off if a session had switched it on. Never throws.
    com.kidslauncher.mdm.follow.FollowSessions.apply(
        context,
        decision,
        staysOn = locationStaysOn(
            enforcedLocationPolicy(decision.policy), hardeningForcesOn, ZoneWatch.zonesOn(context, decision.policy), followLive = false,
        ),
    )
    // Design 24b: a parent-PIN window that ended (this sync ends an override) locks again now,
    // before the status report, so the report carries the relock.
    try {
        WindowRelock.relockInSync(context)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Relock in the sync failed", e)
    }
    // A lock that began with this policy (a lift ended early, a new rule): show it now, also over
    // an app (not over a call), then re-arm the boundary alarm and the screen-time timer.
    val appContext = context.applicationContext
    Handler(Looper.getMainLooper()).post {
        if (previousReason == LockReason.NONE && reason != LockReason.NONE && !OngoingCalls.hasLiveCall) {
            LockActivity.start(appContext)
        }
        TimeRulesRuntime.recheck(appContext)
    }

    // A `ring`/`locate` command means the admin explicitly wants to know where the device is right
    // now, worth the cost of an active GPS/network fix - every other sync (the background chain,
    // push-triggered syncs, and manual "Sync now") follows the parent's location policy instead
    // (off / on request / every N minutes, see locationAction), so location isn't forcing an
    // active fetch (visible location indicator, slower sync) on every single cycle.
    // Design 64 step 2: a zone fence's crossing and its confirming alarm ask for a fresh fix too.
    // Design 64 §4.4: which path - the parent's "locate now" and a crossing's confirming fix are
    // the precise one (GPS first), a crossing's first fix the balanced one.
    // The fences, the series and the queue hang on the zone watch (qa-design-64-step2-code Q-2); the
    // heartbeat and the motion gate on the still rule, every Regularly phone (design 124 D1).
    val zonesOn = ZoneWatch.zonesOn(context, decision.policy)
    val stillOn = ZoneWatch.stillOn(context, decision.policy)
    val zoneFix = ZoneWatch.takeFreshWanted()?.takeIf { zonesOn }
    // Security review P-L2: only `locate` asks where the phone is - a `ring` is no request for the location.
    val commandFix = ranCommand?.command == "locate"
    val forceFreshLocation = commandFix || zoneFix != null
    val preciseFix = commandFix || zoneFix == FreshKind.PRECISE
    val locationPolicy = enforcedLocationPolicy(decision.policy)
    // Security review P-L3: location "Off" - no fix from before the switch stays on the phone.
    // Design 167 D8: and Følg's queue with it.
    if (locationPolicy?.mode == "off") {
        LocateCommands.clearCachedFix(context)
        com.kidslauncher.mdm.follow.FollowSessions.dropQueue(context)
    }
    // P-L2: Location goes back off after a fix unless the CONFIG_LOCATION switch, the zone watch or a Følg session
    // (design 167 D9) needs it on.
    // 2026-10-25: the shutdown's last position goes by this policy (never "Off"), and the battery's
    // low edge takes one balanced fix in this sync (LowBatteryFix) - or reports a fix of its own
    // under 2 minutes old (qa-last-position-code Q-7).
    PowerEvents.noteLocationPolicy(locationPolicy)
    val lowBatteryFix = LowBatteryFix.take(
        context,
        deviceOwner = dpm.isDeviceOwnerApp(context.packageName),
        policy = locationPolicy,
        systemLocationOn = QuickControls.isLocationEnabled(context),
        ownFixAgeMs = LocateCommands.cachedQueued()?.let {
            com.kidslauncher.mdm.zones.fixAgeMs(it, android.os.SystemClock.elapsedRealtime(), BootClock.bootCount())
                ?: (System.currentTimeMillis() - it.timeMs)
        },
    )
    val location = currentLocationReport(
        context, dpm, admin, forceFreshLocation, preciseFix, zoneFix != null, zonesOn, stillOn, locationPolicy, lowBatteryFix,
        staysOn = locationStaysOn(locationPolicy, hardeningForcesOn, zonesOn, com.kidslauncher.mdm.follow.FollowSessions.live),
        explicit = commandFix,
    )
    val locationOff = locationPolicy?.mode == "off"
    // Location Off, or no zones watched: the queue is emptied before the report, which carries no
    // extras - nothing kept from before the switch is sent (Q-5).
    val queueOff = locationOff || !zonesOn
    if (queueOff) ZoneWatch.clearQueue(context)
    // The fixes that waited for a report (a crossing's in a tunnel), without this report's own.
    val extraFixes = if (queueOff) null else extraLocations(ZoneWatch.queue(context), location.fix)

    // Catalog downloads (design 13): the list and the queue before the report, so it carries the
    // queue; the downloads themselves run outside the sync (AppDownloads). The switch is the
    // enforced policy's - the override and the pause don't lift it (it guards data, not the kid).
    AppDownloads.wifiOnly = decision.policy?.appUpdatesWifiOnly == true
    checkForTrackedAppUpdates(context, api)

    // Design 77: expiry and the outbox at every sync, then the held and blocked senders (who and when, never what) -
    // before the report, so its counts are this sync's. Never throws.
    com.kidslauncher.mdm.sms.SmsRuntime.syncTick(context)
    com.kidslauncher.mdm.sms.SmsRuntime.postHeld(context, api)

    // Best-effort - a failed report must never affect the lock decision above.
    var zoneQueueDone = false
    // Design 161 (code QA M): the screen time days are posted only after a report the server took.
    var reportTaken = false
    // Design 87: the logos the report's answer asks for, uploaded among the cosmetic steps below (R2-M4).
    var wantedLogos: List<String> = emptyList()
    try {
        // The current blocks and how many in all (design 24b fix, QA of cmd-expiry Low 2).
        val blocks = WindowRelock.reportBlocks(context)
        val lockState = com.kidslauncher.mdm.lock.PinLockRuntime.report(context)
        // Design 76 D3: the outside sightings go in every report; they leave the phone only after a 2xx over a
        // connection that passed the built-in set, or over the tailnet (R-2).
        val tlsSent = ServerPinStore.ring(context)
        // Design 138 D3: the connected network for the zone page's Confirm (the callback read when redacted, at most 1 s).
        val zoneWifi = com.kidslauncher.mdm.places.WifiPlaces.reportWifi(context)
        // Design 95 §3.5: a heartbeat while only its fields moved and the server takes them, else the full report
        // (gzip'd while the policy says so) - see StatusReports.kt.
        val sent = sendReport(
            report = statusReportOf(
                context, reason, policyState(freshOutcome, cached, policyEverApplied), decision,
                location, extraFixes, lockState, blocks, tlsSent,
                seenOf(policyHandshake, ServerPinStore.network(context), System.currentTimeMillis()),
                zoneWifi = zoneWifi,
            ),
            heartbeat = heartbeatOn(decision.policy),
            gzip = decision.policy?.statusGzip == true,
            owner = HeartbeatAckStore.ownerOf(serverUrl, credential.ownerId),
            acks = HeartbeatAckStore.of(context),
            nowMs = System::currentTimeMillis,
            // Design 87 (R2-L7): read at once (bounded) and closed; a body that fails to read is nothing wanted, and
            // never makes a taken report a failed one.
            read = { body ->
                try {
                    body?.use { it.byteStream().use(::readWantedLogosBody) }
                } catch (e: Exception) {
                    // `use` closed the body.
                    Log.w(LOG_TAG, "The status answer's body didn't read: ${e.javaClass.simpleName}")
                    null
                }
            },
        ) { body, encoding -> api.sendStatus(body, encoding) }
        // A 204, an empty or unreadable body is nothing wanted. A 200 is still a 2xx below - `sent.isSuccessful` is
        // unchanged by the body.
        wantedLogos = try {
            wantedLogosOf(sent.code, sent.body)
        } catch (e: Exception) {
            emptyList()
        }
        if (sent.isSuccessful) ServerPinStore.reported(context, tlsSent, pinConnection(apiPath, sent.raw.handshake))
        reportTaken = sent.isSuccessful
        // Design 64 step 2: what the server took leaves the queue; a report it didn't take leaves
        // its fix there for the next one.
        afterZoneReport(context, extraFixes, location.fix, sent.isSuccessful, queueOff)
        zoneQueueDone = true
        // Design 59 (qa-59-step4-code N2): the relocks are told only by a report the server took.
        if (sent.isSuccessful) com.kidslauncher.mdm.lock.AndroidLock.relocksReported(lockState.keyguardRelocks)
        // The report just landed, so this doesn't need to stay pending - if it was never used,
        // this is a harmless false->false write.
        mdm.offlineOverrideUsedPendingReport(false)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Status report failed", e)
        if (!zoneQueueDone) afterZoneReport(context, extraFixes, location.fix, accepted = false, locationOff = queueOff)
    }

    // `locate` is answered after the report that carries the fix, with the fix's accuracy and age.
    ranCommand?.takeIf { it.command == "locate" }?.let { command ->
        val (ok, message) = locateResultMessage(location.action, location.accuracyMeters, location.ageSeconds)
        CommandAnswers.result(context, api, command, ok, message)
    }

    // Crashes since the last sync (hash + short trace, no personal data) for the device page.
    com.kidslauncher.mdm.crash.CrashReports.upload(context, api)
    // Parent-PIN uses, wrong tries and lockouts (design 24): with the sync, never on their own.
    ParentPinEvents.upload(context, api)
    // The phone turned off and on (design 38): the start and any kept shutdown, until accepted.
    PowerEvents.upload(context, api)
    // The kid's request for more time (design r13 §2.4): a pending one, until its 30 minutes are over.
    com.kidslauncher.mdm.timerules.TimeRequests.upload(context, api)
    // The kid's contact requests from the phone book (design 77 §14): each pending one, until it is taken or a week old.
    com.kidslauncher.mdm.calls.ContactRequests.upload(context, api)
    // Command receipts and results that didn't get through when they were made (security review L12).
    CommandAnswers.flush(context, api)
    // Retention (cleanup 2026-10-06): blocked calls older than 30 days leave the call log.
    com.kidslauncher.mdm.calls.BlockedCallLog.pruneIfDue(context)

    // After enforcement and the report: photos are cosmetic and may take a moment to download.
    if (freshPolicy != null) ContactPhotos.sync(context, api)
    // Wallpapers likewise (design 08): download the allowed photos, delete the rest, and put the
    // shown one on the system wallpaper right away if it changed. Cosmetic - never fails a sync.
    if (freshPolicy != null) {
        try {
            com.kidslauncher.mdm.ui.wallpaper.WallpaperStore.sync(context, api)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MdmSyncWorker", "Wallpaper sync failed", e)
        }
    }

    // Vibb music (design 21 §3): the library, listings, covers and own files for the music app, its
    // managed config and the bridge's nudge. Never fails a sync.
    try {
        com.kidslauncher.mdm.music.MusicSync.sync(context, decision.policy, fetch = freshPolicy != null)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Music sync failed", e)
    }

    reportBlockedDnsEvents(context, api)
    // Design 161 D12: the finished days of screen time counted and, after a report the server took, the unsent ones
    // posted - cosmetic for the sync, after every time-critical step (R2-M4); never fails a sync.
    com.kidslauncher.mdm.timerules.ScreenUseHistory.countAndSend(context, api, policyAccepted = decision.policy != null, send = reportTaken)
    // Design 162 D10: the kid's unsent ticks on the parents' notes, after the report; never fails a sync.
    com.kidslauncher.mdm.notes.ParentNotesStore.sendPending(context)
    // Design 167 D8: Følg's leftovers after a session, back to back until the queue is empty; never fails a sync.
    com.kidslauncher.mdm.follow.FollowSessions.postLeftovers(context)
    // Design 87 §4.4: the wanted app logos - cosmetic, after every time-critical step (R2-M4), at most 20 s in all;
    // never fails a sync.
    com.kidslauncher.mdm.appdisplay.AppLogos.upload(context, api, wantedLogos)
    // Design 75: the lock's weather - the policy's switch and location mode, then a pull when due (its own 15 s call
    // timeout and in-flight guard; never fails a sync). Before the self-update commit: nothing may run after it.
    com.kidslauncher.mdm.weather.WeatherPull.afterSync(context, decision.policy)
    // Last of all (handy step 11): committing our own update gets this process killed seconds
    // later. Offline too - the APK was downloaded and checked when the server advertised it.
    commitPendingSelfUpdateIfDue(context, api)

    return freshPolicy != null
}

/**
 * Design 98 §2.2 step 2: a report-only post before a Flymodus turn-on - no policy GET, no apply(), the same heartbeat
 * hash state, under [syncMutex]; [airplaneGoingOn] makes the parent's page say "Flymodus på". The caller bounds it
 * (5 s). Returns whether the server took it.
 */
suspend fun postReportOnly(context: Context, airplaneGoingOn: Boolean): Boolean = syncMutex.withLock {
    val mdm = LauncherPreferences.mdm()
    val serverUrl = mdm.serverUrl()
    val credential = DeviceCredentials.current(context)
    if (serverUrl.isNullOrBlank() || credential == null) return false
    try {
        val api = createMdmApi(serverUrl, credential, path = serverPathNow(serverUrl))
        val decision = currentPolicyDecision()
        val policy = decision.policy
        val reason = mdm.lockReason()
        val sent = sendReport(
            report = statusReportOf(
                context, reason, policyState(FreshOutcome.UNREACHABLE, cachedPolicy(), everManaged(mdm.policyEverApplied(), EnrolmentWitness.policyApplied(context))), decision,
                LocationOutcome(LocationAction.NONE, null, null, null), null, com.kidslauncher.mdm.lock.PinLockRuntime.report(context),
                WindowRelock.reportBlocks(context),
                ServerPinStore.ring(context), null, airplaneGoingOn,
            ),
            heartbeat = heartbeatOn(policy),
            gzip = policy?.statusGzip == true,
            owner = HeartbeatAckStore.ownerOf(serverUrl, credential.ownerId),
            acks = HeartbeatAckStore.of(context),
            nowMs = System::currentTimeMillis,
            read = { body ->
                runCatching { body?.close() }
                null
            },
        ) { body, encoding -> api.sendStatus(body, encoding) }
        sent.isSuccessful
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The report-only post failed: ${e.javaClass.simpleName}")
        false
    }
}

/**
 * The full status report (`POST /api/devices/status`) as this sync builds it - also the report-only post before a
 * Flymodus turn-on ([postReportOnly], design 98 §2.2 step 2), with [airplaneGoingOn].
 */
private fun statusReportOf(
    context: Context,
    reason: LockReason,
    policyState: String,
    decision: PolicyToApply,
    location: LocationOutcome,
    extraFixes: List<QueuedFix>?,
    lockState: com.kidslauncher.mdm.server.dto.LockStateReport,
    blocks: Pair<List<com.kidslauncher.mdm.server.dto.RelockBlockReport>, Int>?,
    tlsSent: List<OutsideRow>,
    seen: ServerTlsSeen?,
    airplaneGoingOn: Boolean = false,
    zoneWifi: com.kidslauncher.mdm.server.dto.ZoneWifiReport? = null,
): StatusReportRequest {
    val mdm = LauncherPreferences.mdm()
    return StatusReportRequest(
        lockReason = reason.name,
        kioskEngaged = mdm.kioskEnabled(),
        installedApps = collectInstalledApps(context),
        appVersion = BuildConfig.VERSION_NAME,
        appVersionCode = BuildConfig.VERSION_CODE,
        offlineOverrideUsed = mdm.offlineOverrideUsedPendingReport(),
        location = location.report,
        policyState = policyState,
        restrictionsPaused = RestrictionsPause.isActive(),
        capabilities = STATUS_CAPABILITIES,
        callState = CallStateReport.build(context),
        notificationListenerEnabled = BadgeStore.accessGranted(context),
        timeState = TimeRulesRuntime.report(context, decision.policy, reason),
        installMode = PlayRuntime.installModeReport(context),
        playWindowActive = decision.policy?.allowlist != null && PlayRuntime.updateWindowActive(context),
        playStoreSuspendable = PlayRuntime.storeSuspendable(context),
        lockState = lockState,
        screenTimeoutSeconds = ScreenTimeout.currentSeconds(context),
        backupServiceEnabled = BackupService.reportedState(context),
        ringerMode = ringerModeName(QuickControls.ringerMode(context)),
        interruptionFilter = interruptionFilterName(QuickControls.interruptionFilter(context)),
        updateFence = UpdateFence.report(context, decision.policy),
        notificationCancels = com.kidslauncher.mdm.badges.NotificationRuleRuntime.report(),
        appDownloads = try {
            AppDownloads.report(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Download report failed", e)
            null
        },
        bootCover = try {
            com.kidslauncher.mdm.lock.BootCover.report(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Boot cover report failed", e)
            null
        },
        musicState = try {
            com.kidslauncher.mdm.music.MusicStatus.report(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Music report failed", e)
            null
        },
        batteryOptimizationExempt = BatteryExemption.exempt(context),
        relock = WindowRelock.lastReport(context),
        unseenBoots = BootWitness.report(context),
        foreignAccess = ForeignAccess.report(context),
        relockBlocks = blocks?.first,
        relockBlocksTotal = blocks?.second,
        remoteWipeReady = LocateCommands.remoteWipeReady(context),
        adminPoliciesPending = AdminPolicies.pending(context),
        clockFormatApplied = ClockFormatSetting.report(context, decision.policy),
        // Design 36 §4.2: only while the VPN runs with the parent's own server.
        dnsUpstream = KidVpnService.dnsUpstreamReport(),
        battery = BatteryStatus.report(context).also { LowBatteryFix.observe(context, it) },
        writeSettingsGranted = WriteSettingsAccess.granted(context),
        // S-L10's fix round: the server shows Leave Tailnet only while this says true.
        tailnetJoined = TsnetClient.joined(context),
        extraLocations = extraFixes?.map { it.toReport() },
        zoneWatch = ZoneWatch.report(context, still = location.still, wifi = zoneWifi),
        calendar = try {
            com.kidslauncher.mdm.calendar.CalendarStore.report(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Calendar report failed: ${e.javaClass.simpleName}")
            null
        },
        smsState = try {
            com.kidslauncher.mdm.sms.SmsRuntime.report(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "SMS report failed", e)
            null
        },
        dataRoaming = MobileNetworkRuntime.dataRoamingReport(context),
        mobileData = try {
            MobileNetworkRuntime.mobileDataReport(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Mobile data report failed: ${e.javaClass.simpleName}")
            null
        },
        // Design 116 §3.1: computed now, from the live service (never a stored state).
        vpnFilter = VpnFilterWatch.report(context),
        serverTls = ServerTlsReport(
            enforcing = ServerPinStore.enforce(context),
            seen = seen,
            outside = tlsSent,
        ),
        airplaneMode = com.kidslauncher.mdm.assistant.AirplaneRuntime.report(context, airplaneGoingOn),
        shortcuts = com.kidslauncher.mdm.shortcuts.ShortcutsRuntime.report(context),
        // Design 102 §6.2: the Wi-Fi sign-in window's handler, today's use and the last sessions (the window's files
        // folded in first).
        captivePortal = com.kidslauncher.mdm.portal.PortalRuntime.report(context),
        // Design 102 §6.2: Chrome's login role on this phone.
        loginBrowser = BrowserConfig.report(context),
        // Design 107 §2: the channels turned off, read now (a block-state broadcast only asked for this sync sooner).
        notificationChannels = com.kidslauncher.mdm.notify.NotificationChannelsReader.read(context),
        // The apps with notification access, read now (the PWA names one the parent didn't give in orange).
        notificationListeners = NotificationListenersReader.read(context),
        // Design 115 §2.8: whether app push is held for the apps' network (the Attention guard on the server reads it).
        unifiedPush = com.kidslauncher.mdm.push.up.UpRuntime.report(context),
        // Design 110 §7.5: the map links' target and the steps (the server keeps the reach of a report outside a pause).
        mapLinks = com.kidslauncher.mdm.map.MapLinksRuntime.report(context),
        // Design 114 §4.1: the setup readings no other field carries, and the hold's end while it lasts.
        setup = try {
            com.kidslauncher.mdm.setup.SetupReadings.report(context).json()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Setup report failed: ${e.javaClass.simpleName}")
            null
        },
        // Design 161 D25: today's screen time so far, a heartbeat field (read again at most every 15 minutes).
        screenToday = try {
            com.kidslauncher.mdm.timerules.ScreenTimeToday.forReport(context)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Screen time today failed: ${e.javaClass.simpleName}")
            null
        },
    )
}

/** Drains whatever [KidVpnService] has queued via [BlockedEventLog] since the last successful
 * report - best-effort, same as the status report above; only clears the queue once the server
 * call actually succeeds, so a failed report doesn't silently lose events. */
private suspend fun reportBlockedDnsEvents(context: Context, api: MdmApi) {
    val events = BlockedEventLog.drain(context)
    if (events.isEmpty()) return
    try {
        api.sendDnsEvents(events)
        BlockedEventLog.clearReported(context, events.size)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Blocked-DNS-event report failed", e)
    }
}

/**
 * The remote commands: design 24b's `end_windows`/`allow_blocked`/`start_pause` (each followed by
 * one more sync),
 * and Find My Device's ring/stop_ring/lock/wipe, or `locate` (nothing here:
 * the sync takes a fresh fix for the status report - bypassing the throttle - and answers the
 * command after the report with the fix's accuracy and age; the PWA's "Update location now"
 * queues it). A `wipe` that works never reports - the phone reboots into the reset; one the
 * platform refuses reports the failure (security review M8).
 *
 * Security review L12: every command is confirmed (receipt) before it runs - a wipe's only answer
 * when it works -, and a command the server delivers again (our receipt didn't arrive) is
 * confirmed again but never run twice ([CommandAnswers.begin]). Returns the command it ran, without
 * `set_kid_pin`'s PIN.
 *
 * Design 59 §3.5: `set_kid_pin` is checked against [kidLock] - the same fresh answer's, whose hash the PIN must
 * match (a replayed or stale command's PIN doesn't) - and runs before this sync's apply.
 */
private suspend fun dispatchPendingCommand(
    context: Context,
    api: MdmApi,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    pending: PendingCommand?,
    kidLock: KidLock?,
): PendingCommand? {
    if (pending == null || !dpm.isDeviceOwnerApp(context.packageName)) return null

    val fresh = CommandAnswers.begin(context, pending)
    CommandAnswers.receipt(context, api, pending)
    if (!fresh) {
        Log.i(LOG_TAG, "Command ${pending.id} (${pending.command}) delivered again - confirmed, not run twice")
        return null
    }

    when (pending.command) {
        "ring" -> {
            LocateCommands.ring(context)
            reportCommandResult(context, api, pending, success = true, message = "ringing")
        }

        "stop_ring" -> {
            LocateCommands.stopRingAndRestore(context)
            reportCommandResult(context, api, pending, success = true, message = "stopped")
        }

        "lock" -> {
            // Handy's PIN lock when it's active (step 10): LOCKED and shown, then the screen off.
            val ours = com.kidslauncher.mdm.lock.PinLockRuntime.lockNow(context)
            val ok = LocateCommands.lock(dpm, admin)
            reportCommandResult(context, api, pending, ok, lockAnswer(ok, ours, com.kidslauncher.mdm.lock.AndroidLock.gateNow(context)))
        }

        // Design 59 §3.5: the Child PIN for Android's lock - never stored, cached or logged; the answer names no PIN.
        com.kidslauncher.mdm.lock.SET_KID_PIN_COMMAND -> {
            val answer = com.kidslauncher.mdm.lock.AndroidLock.applyPinCommand(context, kidLock, pending.pin)
            reportCommandResult(context, api, pending, answer.success, answer.message)
        }

        // Only reached when the wipe didn't take the phone down at once: a refusal or a call that
        // returned is a failure the parent sees (security review M8, QA Low 3).
        "wipe" -> {
            val (outcome, message) = LocateCommands.wipe(dpm)
            reportCommandResult(context, api, pending, success = wipeSucceeded(outcome), message = message)
        }

        // Design 24b: "Lock the phone again now" - the pause or override and Play install mode
        // end, and the phone locks again (the relock right after this sync's apply, or the worker).
        "end_windows" -> {
            val ended = WindowRelock.lockAgain(context, RelockTrigger.COMMAND)
            // Play's install mode or Aurora's by-hand window (design 150 §2.3), whichever is open.
            val installMode = com.kidslauncher.mdm.play.PlayRuntime.installStore(context) != null
            if (installMode) com.kidslauncher.mdm.play.PlayRuntime.endInstallMode(context)
            reportCommandResult(context, api, pending, success = true, message = endWindowsResult(ended, installMode))
            // A command queued behind it (a lock, a locate) follows within seconds (QA #8).
            requestFollowUpSync(context)
        }

        // Design 24b's fix round (QA High 1): the parent app's pause - the same 2 hours as the
        // Settings switch, locking again by itself, without the PIN on a phone that may have an
        // app able to read it.
        "start_pause" -> {
            // Design 114 §6.1.2: the setup hold stays as it is - a 2-hour pause would shorten it.
            if (RestrictionsPause.holdActive()) {
                reportCommandResult(context, api, pending, success = true, message = "in setup")
            } else {
                RestrictionsPause.start(context, BootClock.windowStart(RESTRICTIONS_PAUSE_DURATION_MS))
                reportCommandResult(context, api, pending, success = true, message = "paused for 2 hours")
            }
            requestFollowUpSync(context)
        }

        // Design 24b: "Allow these apps" - the blocks the PWA listed go (QA of cmd-expiry, Low 1);
        // this sync's apply shows them.
        "allow_blocked" -> {
            val listed = pending.allow?.associate { it.packageName to it.signer?.lowercase() }
            val count = WindowRelock.allowBlocked(context, listed)
            reportCommandResult(context, api, pending, success = true, message = "allowed: $count apps")
            requestFollowUpSync(context)
        }

        // Answered after the status report that carries the fresh fix (performMdmSync).
        "locate" -> {}

        // Security review S-L10: the parent's "Leave tailnet" - tsnet stops and its node state goes (refused while the
        // server address is a tailnet one). This sync's API client pointed at the closed proxy: the answer waits in the
        // outbox, and performMdmSync rebuilds the client before its next call (the fix round's nit 1); the outbox is
        // flushed after the status report.
        LEAVE_TAILNET_COMMAND -> {
            val (ok, message) = TsnetClient.leave(context)
            CommandAnswers.keep(context, pending, ok, message)
            requestFollowUpSync(context)
        }

        // Design 37: the parent's Install Now - this sync goes on to the list (download, settle)
        // and, last, the commit; the answer comes from the settle or a failure.
        INSTALL_NOW_COMMAND -> {
            startInstallNow(context, api, pending)
            // A command queued behind it follows within seconds (QA L7).
            requestFollowUpSync(context)
        }

        else -> {
            Log.w(LOG_TAG, "Unknown pending command: ${pending.command}")
            reportCommandResult(context, api, pending, success = false, message = "unknown command - update the launcher")
        }
    }
    return if (pending.pin != null) pending.copy(pin = null) else pending
}

/**
 * The remote `lock`'s answer (the server's `locate::reword` words): the screen didn't lock; Android's PIN is the gate
 * (design 59 §3.9, [androidGate]: our LOCKED as its face, or our credential alone - `lockNow` asks for the Child PIN);
 * "handy lock" (kept for the wire; not reached since design 132: our lock is always the face); or Android's alone
 * (no Child PIN).
 */
internal fun lockAnswer(ok: Boolean, ours: Boolean, androidGate: Boolean): String = when {
    !ok -> "failed to lock"
    androidGate -> "locked (android pin)"
    ours -> "locked (handy lock)"
    else -> "locked (Android)"
}

/**
 * Install Now received (design 37 §4.2): a record of another command is answered first - with its
 * own failure, else "superseded" (failed, QA L5) -, then this one is stored with the running
 * versionCode; the ordinary gate's last wait is forgotten (QA L4) and a download
 * waiting for Wi-Fi is gated again (the override is read live, [AppDownloads]' `gate`).
 */
private suspend fun startInstallNow(context: Context, api: MdmApi, pending: PendingCommand) {
    val receipt = installNowOnReceipt(
        InstallNow.load(context), pending.id, pending.requestedAt, pending.releaseTag, BuildConfig.VERSION_CODE.toLong(),
    )
    receipt.answerOld?.let { (old, message) ->
        CommandAnswers.result(
            context, api, PendingCommand(old.commandId, INSTALL_NOW_COMMAND, old.requestedAt),
            success = false, message = message,
        )
    }
    Log.i(LOG_TAG, "Install Now ${pending.id} (row showed ${pending.releaseTag})")
    InstallNow.store(context, receipt.store)
    SelfUpdate.lastWait = null
    try {
        AppDownloads.request(context, "install_now")
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't start the downloads for Install Now", e)
    }
}

/**
 * Install Now's answer when there is one ([installNowOutcome]): from the new process after the
 * update ("installed"), a failure recorded anywhere ([InstallNow.fail]), or what the list says.
 * The answer waits in the outbox when the server can't be reached.
 */
private suspend fun settleInstallNow(context: Context, api: MdmApi, row: LauncherRow) {
    val record = InstallNow.load(context) ?: return
    val (ok, message) = installNowOutcome(record, BuildConfig.VERSION_CODE.toLong(), row)
        .answer(BuildConfig.VERSION_NAME) ?: return
    Log.i(LOG_TAG, "Install Now ${record.commandId}: $message")
    CommandAnswers.result(context, api, PendingCommand(record.commandId, INSTALL_NOW_COMMAND, record.requestedAt), ok, message)
    InstallNow.clearCommand(context, record.commandId)
}

private fun requestFollowUpSync(context: Context) {
    try {
        com.kidslauncher.mdm.push.SyncRunner.request(context, "command_followup")
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't request the follow-up sync", e)
    }
}

/** What a command did - kept for the next sync if it doesn't get through (security review L12). */
private suspend fun reportCommandResult(context: Context, api: MdmApi, command: PendingCommand, success: Boolean, message: String?) =
    CommandAnswers.result(context, api, command, success, message)

/** The zone queue after the status report (design 64 step 2, `queueAfterReport`); never throws. */
private fun afterZoneReport(context: Context, extras: List<QueuedFix>?, fix: QueuedFix?, accepted: Boolean, locationOff: Boolean) {
    try {
        ZoneWatch.afterReport(context, extras.orEmpty(), fix, accepted, locationOff)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Zone queue update failed", e)
    }
}

/** What the sync did about location: the report (if any) and its fix as the zone queue keeps it,
 * for `locate` the fix's details, and [still] - `zone_watch.still` (`reportStill`, Q-3). */
private class LocationOutcome(
    val action: LocationAction,
    val fix: QueuedFix?,
    val accuracyMeters: Float?,
    val ageSeconds: Long?,
    val still: Boolean = false,
) {
    val report: LocationReport? get() = fix?.toReport()
}

/**
 * [policy] `null` = no policy (a never-managed phone): the old behaviour. The action is the pure
 * [syncLocationAction]: without the still rule ([stillOn] false - not Regularly, not owner or not
 * managed) exactly `locationAction`. On a Regularly phone (design 64 step 2, design 124 D1), zones or
 * not, no command is the heartbeat ([heartbeatDue]): a fresh fix only when due, no kept fix (zones
 * only) is younger than the interval and the motion gate doesn't say the phone stayed put since the
 * last fresh fix (`STILL`, at most 4 h) or since a failed try within its back-off (`QUIET`); every due
 * call and fresh fix stamps the beat. A crossing's sync ([crossing], [forceFresh] through
 * `ZoneWatch.takeFreshWanted`) and `locate` always fix - [precise] (`locate`, a crossing's confirm)
 * GPS first, a crossing's first fix and the heartbeat `FRESH_BALANCED`; [explicit] (`locate` alone)
 * the fused provider first, up to a minute ([preciseFix]). The kept slot becomes the reported fix
 * only at a due `KEPT` or a crossing's sync (Q-1). After any attempt the motion flags hear it
 * ([MotionGate.afterTry], against the fire count read before it, M1); a genuinely fresh fix taken
 * while the gate said `STILL` is checked against the vouched one (D7). Design 125: with the network provider off the
 * attempt is the Wi-Fi places' ([WifiPlaces.Ask]) - a learned fix from the 2-min fallback is reported but not fresh,
 * and the 4-h cap try may renew the still vouch through a zone link (D12: `still: true`, a new 4-h step from
 * `ZoneWatch.vouchRenewedMs`); a learned fix never contradicts the sensor and is never the vouched side (D15).
 * Design 124 D5 amended 2026-11-25: a failed try at or past the cap with no fire is no move - `STILL` goes on, the
 * next try after `capRetryMs` (`ZoneWatch.stillCapFails`, counted here, cleared by a fresh fix or a renewal), up to
 * `STILL_CEILING_MS` from the vouch. The cap try itself keeps the vouch as the cached fix unless it brings a genuinely
 * fresh fix (code QA H1, `capTryTakes`) and, failed, re-sends it with `still` (`capTryResends`) or reports none; `still`
 * past the cap goes only with the vouch itself (code QA L4).
 */
private suspend fun currentLocationReport(
    context: Context,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    forceFresh: Boolean,
    precise: Boolean,
    crossing: Boolean,
    zonesOn: Boolean,
    stillOn: Boolean,
    policy: LocationPolicy?,
    lowBatteryFix: LowFix,
    staysOn: Boolean,
    explicit: Boolean,
): LocationOutcome {
    if (!dpm.isDeviceOwnerApp(context.packageName)) return LocationOutcome(LocationAction.NONE, null, null, null)
    LocateCommands.restoreAfterDeadFix(context, dpm, admin, staysOn)
    val now = System.currentTimeMillis()
    val lastOwnFix = LauncherPreferences.mdm().lastActiveLocationFetchAtMs()
    // The motion, the fire count and since when the phone is still, read together before any fix (M1).
    val motionNow = if (stillOn) MotionGate.snapshot(context) else null
    val motion = motionNow?.motion ?: Motion.NO_SENSOR
    // Design 146 build: a kept satellite fix that 145's keep refuses against the reported link fix now (kept before that
    // fix came) is dropped, so no `KEPT` beat or crossing promotes it.
    val networkOff = context.getSystemService(android.location.LocationManager::class.java)?.let { WifiPlaces.networkOff(it) } == true
    val kept = if (zonesOn) LocateCommands.keptUnreported()?.takeUnless { WifiPlaces.keptRefused(context, it, networkOff) } else null
    // The still skip and `still` count from the last genuinely fresh own fix (F-3), or a zone link's later renewal of
    // its vouch (design 125 D12).
    val lastFreshFix = if (stillOn) ZoneWatch.lastFreshFixMs(context) else lastOwnFix
    val stillFrom = if (stillOn) maxOf(lastFreshFix, ZoneWatch.vouchRenewedMs(context)) else lastOwnFix
    // Design 134 revision 4 (code QA M1): (A)'s 24-h ceiling counts from the last fresh fix or a renewal by a zone link or
    // an Apple fix - never the connected AP's.
    val ceilingFrom = if (stillOn) maxOf(lastFreshFix, ZoneWatch.ceilingRenewedMs(context)) else lastOwnFix
    // Design 124 D5 (amended 2026-11-25): the failed tries since the vouch's 4 h ran out.
    val capFails = if (stillOn) ZoneWatch.stillCapFails(context) else 0
    // Design 134 D4: the inconclusive tries after a move withheld in a row; code QA L6: a run belongs to one move - any
    // other motion (still, a failed try's, no sensor or a distrusted one) ends it.
    val storedTries = if (stillOn) ZoneWatch.inconclusiveTries(context) else 0
    val inconclusiveTries = com.kidslauncher.mdm.places.inconclusiveTriesNow(storedTries, motion)
    if (inconclusiveTries != storedTries) ZoneWatch.stampInconclusiveTries(context, inconclusiveTries)
    val sync = syncLocationAction(
        policy = policy,
        stillOn = stillOn,
        forced = forceFresh,
        precise = precise,
        nowMs = now,
        // The back-off counts from the last try as the sync stamped it - with the beat's own `now` (QA M1).
        lastOwnFixMs = if (stillOn) ZoneWatch.lastTryMs(context) else lastOwnFix,
        lastBeatMs = if (stillOn) ZoneWatch.lastBeatMs(context) else 0L,
        motion = motion,
        keptFixAgeMs = kept?.let { now - it.timeMs },
        lastFreshFixMs = stillFrom,
        stillSinceMs = motionNow?.stillSinceMs ?: 0L,
        capFails = capFails,
        ceilingFromMs = ceilingFrom,
    )
    val action = withLowBatteryFix(sync.action, lowBatteryFix)
    val beat = sync.beat
    if (stillOn) {
        if (beat == Heartbeat.QUIET) Log.i(ZONE_LOG_TAG, "Location heartbeat: QUIET backoff=${sync.backoffMs / 60_000} min")
        if (beat == Heartbeat.KEPT || (beat == Heartbeat.STILL && capFails == 0)) Log.i(ZONE_LOG_TAG, "Location heartbeat: $beat")
        if (action.fresh || (beat != null && beat != Heartbeat.NOT_DUE)) ZoneWatch.stampBeat(context, now, tried = action.fresh)
        // The kept fix (passive, a series check's) becomes the reported one only here (Q-1).
        if (beat == Heartbeat.KEPT || crossing) LocateCommands.promoteKept(context)
    }
    // P-L3: a cached fix older than the interval is never reported - but the still heartbeat's re-send (Q-3); past the
    // cap only the vouch itself (code QA L4: never a promoted kept fix or a fallback).
    val cachedIsVouch = LocateCommands.cachedQueued()?.timeMs == lastFreshFix
    val stillBeat = reportStill(stillOn, action, motion, now, stillFrom, capFails, cachedIsVouch, ceilingFrom)
    if (beat == Heartbeat.STILL && capFails > 0) {
        val vouch = if (stillBeat) "" else " not the vouch"
        Log.i(ZONE_LOG_TAG, "Location heartbeat: STILL fails=$capFails retry=${sync.backoffMs / 60_000} min$vouch")
    }
    // Design 124 D5 (code QA H1): the cap's try - its attempt may replace the vouch only with a genuinely fresh fix.
    val capTry = beat == Heartbeat.FIX && motion == Motion.STILL
    // The last fresh fix, while it is the reported one (QA L2): what D7 checks a fix taken while the gate says STILL
    // against, and what the moving-car rule measures a fix without a speed from.
    val lastFreshQueued = if (motionNow != null && action.fresh) LocateCommands.cachedQueued()?.takeIf { it.timeMs == lastFreshFix } else null
    // Design 125 D15: only a satellite fix is a vouch D7 compares with.
    // Design 134 D18: after a scan mismatch with no fire since the vouch, the next fresh fix is D7's evidence as if STILL.
    val vouched = lastFreshQueued?.takeIf { d7Applies(motion, motionNow?.mismatched == true, motionNow?.restored == true) && it.provider in VOUCHING_PROVIDERS }
    // Design 125 D12: the heartbeat's 4-h cap try (motion STILL, so a fix is due only because the cap ran out) may renew
    // the vouch through a zone link instead of a new position; design 134 revision 4 (D24) through the connected router
    // on every Regularly phone, zones or not (zonesOn is stillOn with zones; without one the zone link renews nothing).
    val renewable = if (stillOn && beat == Heartbeat.FIX && motion == Motion.STILL) lastFreshQueued else null
    // Design 131: a renewal re-sends the vouch with the vouch's own check - never a better one.
    fun asLocation(q: QueuedFix) = android.location.Location(q.provider ?: "cached").apply {
        latitude = q.latitude
        longitude = q.longitude
        q.accuracy?.let { accuracy = it }
        time = q.timeMs
    }.withFixCheck(q.check)
    // Design 131 (design 125 A9): while the phone is still, an unchecked Wi-Fi fix is compared with the last fresh fix
    // when that is satellites of teaching quality or a checked fix (code QA H2: never a poor indoor satellite fix); an
    // Apple fix within it renews it.
    val stillVouch = if (motionNow != null && action.fresh && com.kidslauncher.mdm.places.appleStillMotion(motion)) {
        ZoneWatch.lastFreshFix(context)?.takeIf {
            it.timeMs == lastFreshFix &&
                com.kidslauncher.mdm.places.stillVouchQualifies(it.provider, it.accuracy, it.satellites, it.check, it.mock, !BuildConfig.DEBUG)
        }
    } else {
        null
    }
    // Design 125b C9.3: the last fresh fix, whatever the motion - a cell fix inside its circle under 4 h is not reported;
    // its age by elapsed realtime (code QA L4), unknown for a fix of another boot.
    val lastFreshSeen = lastFreshQueued?.let { LocateCommands.asLastFresh(it) }
    val places = WifiPlaces.Ask(
        motion,
        motionNow?.movedAtElapsedMs ?: 0L,
        renewable?.let(::asLocation),
        stillVouch?.let(::asLocation),
        lastFreshSeen,
        heartbeat = beat == Heartbeat.FIX,
        vouchFix = if (stillOn) ZoneWatch.lastFreshFix(context) else null,
        mayWithhold = motionNow != null && com.kidslauncher.mdm.places.mayWithhold(beat == Heartbeat.FIX, motion, inconclusiveTries),
        stillCeilingPassed = stillOn && com.kidslauncher.mdm.zones.stillCeilingPassed(now, ceilingFrom),
    )
    // The parent's `locate` waits up to EXPLICIT_FIX_BOUND_MS here, under the sync mutex: rare and asked for, and its
    // fix goes into this report; every other fix keeps its 15 s (preciseFix).
    // P-L3: a cap try's only cached answer is the vouch, re-sent with `still` or dropped below - no age limit, as a still beat's.
    val attempted = LocateCommands.currentLocation(
        context, dpm, admin, action, staysOn, cachedFixMaxAgeMs(policy, stillBeat || capTry), explicit = explicit, places = places,
        capTryAtMs = if (capTry) now else null,
    )
    // A failed cap try (no fresh fix, no renewal): the vouch re-sent with `still` (capTryResends), else no fix (P-L3).
    var capFailed = false
    var capResend = false
    if (places.renewed) {
        ZoneWatch.stampVouchRenewed(context, now, movesCeiling = places.renewedBy != com.kidslauncher.mdm.places.Renewal.CONNECTED)
        Log.i(ZONE_LOG_TAG, "Location heartbeat: STILL renewed by " + places.renewedBy.phrase)
    }
    if (motionNow != null && action.fresh) {
        // The last fresh fix before this attempt's: where a new one lies against it moves since when the phone is still.
        val previousFresh = ZoneWatch.lastFreshFix(context)
        // A genuinely fresh fix of our own (not the cached or an old last-known fallback, Q-6; not a learned fix from
        // the 2-min fallback or a renewed vouch, design 125 M2).
        val fresh = attempted?.takeIf { freshOwnFix(it.time, now) && !places.notFresh && !places.renewed }
        if (fresh != null) ZoneWatch.stampFreshFix(context, fresh.toQueued(LocateCommands.providerOf(fresh)))
        // The moving car: a fix on the move vouches for nothing - every due beat fixes until one at rest.
        val intervalMs = (policy ?: LocationPolicy()).intervalMinutes.coerceAtLeast(MIN_LOCATION_INTERVAL_MINUTES) * 60_000L
        val moving = fresh != null &&
            fixMoving(if (fresh.hasSpeed()) fresh.speed else null, fresh.toQueued(), lastFreshQueued, intervalMs)
        // Design 134: the fresh fix judges the fingerprint's pending events and takes the new vouch's print (D8, D11).
        if (fresh != null) WifiPlaces.afterFreshFix(context, places, fresh.toQueued(LocateCommands.providerOf(fresh)), moving)
        // Design 134 revision 3 (D15, D16): the cap try's conclusive scan clearly isn't the vouch's place and no fresh fix
        // came - STILL ends now, no GPS needed; it reports nothing and never vouches.
        val mismatch = places.mismatch?.takeIf { capTry && fresh == null }
        // Only the heartbeat's own try clears "moved since try" on a failure (L7).
        val held = MotionGate.afterTry(context, motionNow.fires, fresh?.time, heartbeat = beat == Heartbeat.FIX, nowMs = now, moving = moving, withheld = places.withheld || places.slotTimedOut)
        // The owner's report (2026-11-27): a fix on the move, one not at the last fresh fix's place or one taken with no
        // trusted sensor starts since when the phone is still (`StillOrigin.afterFreshFix`), whatever the gate said; a
        // fire during the attempt keeps its own time.
        if (held && fresh != null) {
            MotionGate.afterFreshFix(context, motionNow.fires, fresh.trustedTimeMs(), moving, placeAgainst(previousFresh, fresh.toQueued()), noSensor = motion == Motion.NO_SENSOR)
        }
        // Design 134 D4: the withheld tries in a row after a move; a conclusive try or a fresh fix ends the run.
        val triesNow = if (beat == Heartbeat.FIX && motion == Motion.MOVED) {
            com.kidslauncher.mdm.places.inconclusiveTriesAfter(inconclusiveTries, places.withheld)
        } else {
            inconclusiveTries
        }
        if (triesNow != inconclusiveTries) ZoneWatch.stampInconclusiveTries(context, triesNow)
        // A move during the attempt explains the distance: no contradiction then (QA L1); a learned fix is never the
        // new side of one (design 125 D15: a wrong Wi-Fi fix must not distrust the sensor).
        val satellite = fresh?.provider in VOUCHING_PROVIDERS
        if (held && fresh != null && satellite && motionContradiction(vouched, fresh.toQueued())) ZoneWatch.noteContradiction(context)
        // Design 124 D5 (amended 2026-11-25): a failed try past the cap counts towards the retry's back-off.
        val capFailsNow = stillCapFailsAfter(capFails, beat, motion, fresh != null, places.renewed, held)
        if (capFailsNow > capFails) ZoneWatch.stampStillCapFails(context, capFailsNow)
        if (mismatch != null) {
            MotionGate.scanMismatch(context, motionNow.fires, now)
            ZoneWatch.stampStillCapFails(context, 0)
            Log.i(ZONE_LOG_TAG, "Location heartbeat: STILL ended by a scan mismatch clause=${mismatch.wire}")
        }
        capFailed = capTry && fresh == null && !places.renewed
        if (capFailed) {
            capResend = mismatch == null &&
                capTryResends(LocateCommands.cachedQueued()?.timeMs, lastFreshFix, held, stillVouched(motion, now, stillFrom, capFailsNow, ceilingFromMs = ceilingFrom))
            Log.i(ZONE_LOG_TAG, "Location heartbeat: cap try failed fails=$capFailsNow vouch=" + if (capResend) "re-sent" else "dropped")
        }
        if (beat == Heartbeat.FIX || moving) {
            val result = when {
                places.renewed -> "renewed"
                fresh != null -> "fresh"
                places.withheld -> "inconclusive reason=${places.inconclusive?.wire} n=$triesNow/${com.kidslauncher.mdm.places.INCONCLUSIVE_TRIES_MAX}"
                else -> "none"
            }
            Log.i(ZONE_LOG_TAG, "Location heartbeat: ${beat ?: "forced"} result=$result moving=$moving")
        }
    }
    val location = attempted?.takeIf { !capFailed || capResend }
    val still = stillBeat || places.renewed || capResend
    // Design 134 D14: a fix reported after the vouch that isn't it (a cell fix, an unchecked or fallback Wi-Fi fix, a
    // promoted kept fix) drops the fingerprint.
    if (stillOn && location != null && location.time != ZoneWatch.lastFreshFixMs(context)) {
        com.kidslauncher.mdm.places.StillPrints.drop(context, com.kidslauncher.mdm.places.DropReason.NOT_FRESH)
    }
    location ?: return LocationOutcome(action, null, null, null)
    val accuracy = if (location.hasAccuracy()) location.accuracy else null
    return LocationOutcome(
        action,
        location.toQueued(LocateCommands.providerOf(location)),
        accuracy,
        (location.elapsedRealtimeNanos.takeIf { it > 0 }?.let { android.os.SystemClock.elapsedRealtime() - it / 1_000_000L }
            ?: (System.currentTimeMillis() - location.time)) / 1000,
        still = still,
    )
}

/** The heartbeat's lines go with the zone watch's (design 124 D11: `adb logcat -s ZoneWatch`). */
private const val ZONE_LOG_TAG = "ZoneWatch"

/** Design 125 D15: the providers whose fixes vouch for, and contradict, the motion sensor (D7) - never `vibb_*`. */
private val VOUCHING_PROVIDERS = setOf("gps", "fused")

/**
 * The list of apps tracked server-side (see kid-phone-server's `handlers::tracked_apps`) that are
 * scoped to this device (or the launcher itself, see [TrackedAppUpdate.isLauncher] - always
 * included regardless of scoping), turned into the download queue (design 13 §4): a release that
 * isn't installed, isn't backing off after a failure, isn't installed by Play and isn't between
 * commit and result is wanted; [AppDownloads.reconcile] makes the records exactly that and the
 * runner downloads them outside the sync - Wi-Fi only when the parent says so, never roaming,
 * resumable - and installs them (a catalog app) or keeps our own update pending
 * ([handleLauncherUpdate]; [commitPendingSelfUpdateIfDue], the sync's very last step, commits it
 * in the update window). Without a list (a failed fetch) only installed releases' records and
 * files without a record are swept (QA #4). One app's state never affects another's, or the rest
 * of the sync.
 */
// Generous for a slow install, short enough that an abandoned attempt (process died mid-install,
// AppInstallReceiver's callback somehow never fired) doesn't block retries for long - see
// TrackedAppUpdateState.recordAttemptStarted's own doc comment for the actual bug this guards
// against. Since design 13 the attempt covers only commit -> AppInstallReceiver (the download is
// AppDownloads' record).
internal const val INSTALL_ATTEMPT_TIMEOUT_MS = 10 * 60 * 1000L

// A release that failed to install once is retried automatically after this window rather than
// being skipped forever - see TrackedAppUpdateState's own doc comment for the incident that
// motivated this (a release stuck failed from the since-fixed overlapping-install race showed zero
// notification and zero server-side visibility indefinitely, since nothing ever cleared
// lastFailedTag short of the upstream release itself changing).
private const val FAILED_RETRY_BACKOFF_MS = 60 * 60 * 1000L

private suspend fun checkForTrackedAppUpdates(context: Context, api: MdmApi) {
    val updates = try {
        api.getTrackedAppUpdates().body()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Tracked app update check failed", e)
        null
    }
    if (updates == null) {
        // No list: nothing is dropped for not being advertised (QA #4); waiting downloads go on.
        try {
            AppDownloads.sweepWithoutList(context)
            AppDownloads.request(context, "sync")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Download sweep failed", e)
        }
        // Install Now: the new process answers "installed" also without a list (tsnet before the
        // unlock); nothing else is known.
        settleInstallNow(context, api, LauncherRow.NO_LIST)
        return
    }

    // Design 24b (fix round QA Medium 2): the catalog's pinned signers feed the relock's check.
    WindowRelock.rememberCatalogPins(context, updates)
    val (launcherUpdates, otherUpdates) = updates.partition { it.isLauncher }
    val state = TrackedAppUpdateState.load()
    val wanted = mutableListOf<WantedDownload>()
    // Security review M10: a catalog app the server has no package or signing key for is never
    // downloaded - there would be nothing to check its APK against. Reported as refused.
    val unpinned = mutableMapOf<Long, String>()
    val now = System.currentTimeMillis()
    for (update in otherUpdates) {
        val key = update.id.toString()
        // One source per package (handy step 7): an app Play installed is Play's to update
        // (other signature; Android 14 update ownership). Switching source = uninstall first.
        val installedFrom = update.packageName.takeIf { it.isNotBlank() }
            ?.let { installerOf(context.packageManager, it) }
        if (catalogUpdateBlockedByPlay(installedFrom)) {
            // Not an install failure (code QA L7 of the upstream fixes): reported on every sync it
            // kept a failed row alive for good; the parent's row reads Installed (Play's copy).
            Log.w(LOG_TAG, "Skipping ${update.name}: the installed copy comes from Play")
            continue
        }
        val known = state[key]
        if (update.releaseTag == known?.lastInstalledTag) {
            // Only while Android still has it (the user's emulator, 2026-10-12: an app uninstalled
            // by hand was never installed again). Gone, or older than what we installed: forget
            // the record and queue it like a new release - pins, refusals and backoffs apply.
            val phone = update.packageName.takeIf { it.isNotBlank() }
                ?.let { phonePackage(context.packageManager, it) } ?: PhonePackage.Unknown
            if (catalogReleaseStillInstalled(phone, known?.lastInstalledVersionCode)) continue
            Log.i(LOG_TAG, "${update.name} ${update.releaseTag} is no longer on the phone ($phone) - installing it again")
            TrackedAppUpdateState.forgetInstalled(context, key)
        }
        if (!catalogPinned(update.packageName, update.signerSha256)) {
            Log.w(LOG_TAG, "Skipping ${update.name}: the server has no package and signing key to check it against")
            unpinned[update.id] = update.releaseTag
            continue
        }
        val failedAt = known?.lastFailedAtMs
        if (update.releaseTag == known?.lastFailedTag &&
            failedAt != null &&
            now - failedAt < FAILED_RETRY_BACKOFF_MS
        ) {
            continue
        }
        val attemptStartedAt = known?.attemptStartedAtMs
        if (attemptStartedAt != null && now - attemptStartedAt < INSTALL_ATTEMPT_TIMEOUT_MS) {
            // Committed, waiting for AppInstallReceiver's result - don't fire a second, overlapping
            // attempt for the same target. Confirmed live: checking a second app while the first
            // was still installing caused the first to restart from this exact redundant
            // re-attempt, and the second app's own attempt never completed.
            Log.i(LOG_TAG, "Skipping ${update.name} - an install attempt is already in flight")
            continue
        }
        wanted += update.wanted()
    }
    // The launcher's own update: downloaded by the runner too, committed only in the update
    // window (step 11).
    val launcher = handleLauncherUpdate(context, launcherUpdates.firstOrNull())
    launcher.download?.let { wanted += it.wanted() }
    try {
        AppDownloads.reconcile(context, wanted, otherUpdates.associate { it.id to it.releaseTag }, unpinned)
        AppDownloads.request(context, "sync")
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Queueing the downloads failed", e)
    }
    settleInstallNow(context, api, launcher.row)
}

/** [handleLauncherUpdate]'s answer: the release to download, and what the row says for Install
 * Now's settle (design 37). */
private class LauncherHandled(val download: TrackedAppUpdate?, val row: LauncherRow)

private fun TrackedAppUpdate.wanted() = WantedDownload(
    appId = id,
    tag = releaseTag,
    // The install notification says what the kid sees: the parent's name when there is one (design 14).
    name = com.kidslauncher.mdm.appdisplay.AppDisplay.label(packageName.takeIf { it.isNotBlank() }) ?: name,
    isLauncher = isLauncher,
    downloadUrl = downloadUrl,
    sha256 = sha256,
    packageName = packageName,
    signerSha256 = normalizedSigner(signerSha256),
)

/**
 * The launcher's own row (handy step 11, [launcherUpdateStep]): the APK is downloaded once (by
 * [AppDownloads], design 13) into `noBackupFilesDir` with its SHA-256 and kept as
 * [PendingSelfUpdate] until [commitPendingSelfUpdateIfDue] finds the update window - not
 * re-fetched every sync, replaced by a newer tag, dropped when the release is withdrawn or
 * installed. [update] `null` = the list arrived without the launcher. Returns the release to
 * download, if any.
 */
private fun handleLauncherUpdate(context: Context, update: TrackedAppUpdate?): LauncherHandled {
    val state = TrackedAppUpdateState.load()
    val pendingEntry = TrackedAppUpdateState.pendingEntry()
    val key = update?.id?.toString() ?: pendingEntry?.first ?: return LauncherHandled(null, LauncherRow.NOT_OFFERED)
    val known = state[key]
    // A pending APK on another row (the server's launcher row changed) is stale.
    val pending = pendingEntry?.second?.takeIf { pendingEntry.first == key }
    if (pendingEntry != null && pendingEntry.first != key) SelfUpdate.dropPending(context)
    val now = System.currentTimeMillis()
    val attemptStartedAt = known?.attemptStartedAtMs
    // The server's launcher row names another package (a debug build on a dev phone, the release
    // APK on the server): never ours to install, never downloaded.
    val rowPackage = update?.packageName?.takeIf { it.isNotBlank() }
    if (rowPackage != null && rowPackage != context.packageName) {
        Log.i(LOG_TAG, "The launcher row is $rowPackage, this build is ${context.packageName} - not installing it")
        if (pending != null) SelfUpdate.dropPending(context)
        return LauncherHandled(null, LauncherRow.NOT_OFFERED)
    }
    // Install Now skips the hour after a failure (the tap is the retry); a refusal still holds.
    val installNow = InstallNow.active(context) != null
    val step = launcherUpdateStep(
        refusedTag = known?.refusedTag,
        advertisedTag = update?.releaseTag,
        lastInstalledTag = known?.lastInstalledTag,
        lastFailedTag = known?.lastFailedTag,
        lastFailedAtMs = known?.lastFailedAtMs,
        attemptInFlight = attemptStartedAt != null && now - attemptStartedAt < INSTALL_ATTEMPT_TIMEOUT_MS,
        pending = pending,
        pendingFileOk = SelfUpdate.fileOk(context, pending),
        nowMs = now,
        failedBackoffMs = if (installNow) 0 else FAILED_RETRY_BACKOFF_MS,
        runningVersionCode = BuildConfig.VERSION_CODE.toLong(),
    )
    val row = launcherRow(true, update?.releaseTag, known?.lastInstalledTag, known?.refusedTag, step)
    val download = when (step) {
        LauncherUpdateStep.NOTHING, LauncherUpdateStep.KEEP_PENDING -> null
        LauncherUpdateStep.ALREADY_RUNNING -> {
            // update is non-null here: a withdrawn row never reaches this step.
            Log.i(LOG_TAG, "The launcher row ${update?.releaseTag} is not ahead of the running build ${BuildConfig.VERSION_NAME} - recorded as installed")
            if (pending != null) SelfUpdate.dropPending(context)
            if (update != null) TrackedAppUpdateState.recordInstalled(context, key, update.releaseTag)
            null
        }
        LauncherUpdateStep.DROP_PENDING -> {
            Log.i(LOG_TAG, "Dropping the pending launcher update ${pending?.releaseTag} (installed or withdrawn)")
            SelfUpdate.dropPending(context)
            null
        }
        LauncherUpdateStep.REPLACE_PENDING -> {
            Log.i(LOG_TAG, "Replacing the pending launcher update ${pending?.releaseTag} with ${update?.releaseTag}")
            SelfUpdate.dropPending(context)
            update
        }
        LauncherUpdateStep.DOWNLOAD -> update
    }
    return LauncherHandled(download, row)
}

/**
 * Commits the pending launcher update when the window gate passes ([updateWindowDecision]: night,
 * screen off 30 s, no call, no emergency - or overdue), after checking the file's size and SHA-256
 * and that it is our package and newer ([pendingApkCheck]); the update fence goes up right before
 * `commit()` ([UpdateFence.fenceBeforeCommit]). Inside `performMdmSync`, so under [syncMutex].
 */
private suspend fun commitPendingSelfUpdateIfDue(context: Context, api: MdmApi) {
    val (key, pending) = TrackedAppUpdateState.pendingEntry() ?: return
    val known = TrackedAppUpdateState.load()[key]
    val now = System.currentTimeMillis()
    val attemptStartedAt = known?.attemptStartedAtMs
    if (attemptStartedAt != null && now - attemptStartedAt < INSTALL_ATTEMPT_TIMEOUT_MS) return
    // Install Now (design 37): no backoff (the tap is the retry), no night window, no screen-off -
    // only a call or an emergency holds it. A refused release is still never committed.
    val installNow = InstallNow.active(context) != null
    // A transient failure of this release keeps its APK and waits out the backoff; a refused one
    // is never committed (qa-11-code #4).
    val allowed = if (installNow) {
        known?.refusedTag != pending.releaseTag
    } else {
        pendingCommitAllowed(pending.releaseTag, known?.lastFailedTag, known?.lastFailedAtMs, known?.refusedTag, now, FAILED_RETRY_BACKOFF_MS)
    }
    if (!allowed) {
        if (known?.refusedTag == pending.releaseTag) SelfUpdate.dropPending(context)
        return
    }
    val decision = commitDecision(context, pending, installNow)
    if (installNow) {
        // A call that never ends fails the command after 6 h (qa-37-design R-L4).
        val onCall = decision is UpdateWindowDecision.Wait && decision.reason == UpdateWaitReason.CALL
        if (InstallNow.callWait(context, onCall, android.os.SystemClock.elapsedRealtime())) return
    }
    if (decision is UpdateWindowDecision.Wait) {
        waitForWindow(context, pending, decision, installNow)
        return
    }
    SelfUpdate.lastWait = null
    val file = SelfUpdate.file(context, pending)
    val archive = try {
        context.packageManager.getPackageArchiveInfo(
            file.absolutePath, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
        )
    } catch (e: Exception) {
        null
    }
    val check = pendingApkCheck(
        pending = pending,
        fileSize = file.takeIf { it.isFile }?.length(),
        fileSha256 = try {
            file.takeIf { it.isFile }?.let { SelfUpdate.sha256(it) }
        } catch (e: Exception) {
            null
        },
        archivePackage = archive?.packageName,
        archiveVersionCode = archive?.longVersionCode,
        ownPackage = context.packageName,
        ownVersionCode = BuildConfig.VERSION_CODE.toLong(),
        ourSigners = SelfUpdate.ourSigners(context),
        archiveSigners = SelfUpdate.signers(archive?.signingInfo),
    )
    val appId = key.toLongOrNull()
    when {
        check == PendingApkCheck.OK -> {}
        check == PendingApkCheck.MISSING || check == PendingApkCheck.CORRUPT -> {
            Log.w(LOG_TAG, "Pending launcher ${pending.releaseTag}: ${check.name} - downloading again at the next sync")
            SelfUpdate.dropPending(context)
            // Install Now (qa-37-design R-L2): a file that changed after its own hash check is
            // answered; a missing one is downloaded again at once.
            if (installNow) {
                if (check == PendingApkCheck.CORRUPT) InstallNow.fail(context, INSTALL_NOW_DOWNLOAD_CORRUPT)
                else requestInstallNowSync(context, "install_now_redownload")
            }
            return
        }
        check == PendingApkCheck.SAME_VERSION -> {
            Log.i(LOG_TAG, "Pending launcher ${pending.releaseTag} is the running version - nothing to install")
            TrackedAppUpdateState.recordInstalled(context, key, pending.releaseTag)
            SelfUpdate.dropPending(context)
            // The settle answers "already running" (R-L2).
            if (installNow) requestInstallNowSync(context, "install_now_running")
            return
        }
        check.deterministic -> {
            // The same APK would be refused again: never fenced, downloaded or tried again until
            // the server advertises another release (qa-11-code #4).
            Log.w(LOG_TAG, "Pending launcher ${pending.releaseTag} refused before installing: ${check.name}")
            SelfUpdate.dropPending(context)
            TrackedAppUpdateState.recordRefused(context, key, pending.releaseTag)
            if (installNow) InstallNow.fail(context, check.installNowAnswer)
            appId?.let {
                notifyAppInstallResult(context, it, pending.name, success = false)
                reportInstallFailure(api, it, InstallFailureKind.APK_REFUSED)
            }
            return
        }
    }
    Log.i(LOG_TAG, "Committing launcher ${pending.releaseTag} (${if (installNow) "Install Now" else "update window"})")
    TrackedAppUpdateState.recordAttemptStarted(context, key)
    appId?.let { notifyAppInstalling(context, it, pending.name) }
    // Waits for a catalog install's session copy in progress; from here on the download runner
    // opens no session in this process (design 13 QA #3).
    val started = AppDownloads.installMutex.withLock {
        SelfUpdate.committedInThisProcess = true
        AppInstaller.installSilently(
        context, file, key, pending.name, isLauncher = true, releaseTag = pending.releaseTag,
        beforeCommit = { sessionId ->
            // The archive parse, the hash and the copy into the session took seconds: a wake or a
            // call in between cancels the commit (qa-11-code #2) - only then the fence goes up.
            val again = commitDecision(context, pending, installNow)
            if (again is UpdateWindowDecision.Wait) {
                waitForWindow(context, pending, again, installNow)
                false
            } else {
                UpdateFence.fenceBeforeCommit(context, sessionId, pending.releaseTag)
                // The heartbeat's flags survive only this restart (the owner's Jelly, 2026-12-15).
                MotionGate.beforeSelfUpdate(context)
                true
            }
        },
        commitFailed = {
            UpdateFence.commitFailed(context)
            MotionGate.selfUpdateFailed(context)
        },
        deleteOnFailure = false,
        // Our own package only (pendingApkCheck checked it; the session holds it to that too).
        expectedPackage = context.packageName,
        )
    }
    when (started) {
        InstallStart.COMMITTED -> {}
        InstallStart.DEFERRED -> {
            // Nothing happened: the APK stays pending, no backoff.
            SelfUpdate.committedInThisProcess = false
            TrackedAppUpdateState.clearAttempt(context, key)
            appId?.let { notifyAppInstallResult(context, it, pending.name, success = true) }
        }
        InstallStart.FAILED -> {
            // Couldn't start (no space for the session copy, commit() threw): keep the verified APK
            // and back off an hour (qa-11-code #4) - no new download.
            SelfUpdate.committedInThisProcess = false
            TrackedAppUpdateState.recordFailed(context, key, pending.releaseTag, keepPending = true)
            appId?.let { notifyAppInstallResult(context, it, pending.name, success = false) }
            if (installNow) InstallNow.fail(context, INSTALL_NOW_INSTALL_FAILED_START)
        }
    }
}

/** The commit gate: Install Now's ([installNowDecision]) or the night window's. */
private fun commitDecision(context: Context, pending: PendingSelfUpdate, installNow: Boolean): UpdateWindowDecision {
    val inputs = SelfUpdate.windowInputs(context, pending)
    return if (installNow) installNowDecision(inputs.liveCall, inputs.emergency) else updateWindowDecision(inputs)
}

private fun requestInstallNowSync(context: Context, reason: String) {
    try {
        com.kidslauncher.mdm.push.SyncRunner.request(context, reason)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't ask for Install Now's sync", e)
    }
}

/** The gate said wait: remember why (status report) and, with the screen off - or for Install
 * Now, whatever the screen (design 37 §4.2) -, look again when it could pass. */
private fun waitForWindow(context: Context, pending: PendingSelfUpdate, decision: UpdateWindowDecision.Wait, installNow: Boolean) {
    val changed = SelfUpdate.lastWait != decision.reason
    SelfUpdate.lastWait = decision.reason
    // Install Now (qa-37-code L1): this sync's report went out before the commit step, saying
    // "installing" - one more (coalesced) sync carries the wait's own word to the row.
    if (installNow && changed) requestInstallNowSync(context, "install_now_wait")
    Log.i(LOG_TAG, "Launcher ${pending.releaseTag} waits: ${decision.reason.wire}")
    val recheck = decision.recheckInMs
    if (recheck != null && (installNow || SelfUpdate.screenOffForMs(context) != null)) SelfUpdate.armAlarm(context, recheck)
}

/** Best-effort visibility for the admin site: the launcher's own pending APK refused before
 * installing, so the server shows "Install failed" with [reason] instead of the row just quietly
 * staying as it was. */
private suspend fun reportInstallFailure(api: MdmApi, trackedAppId: Long, reason: String) {
    try {
        api.reportInstallProgress(InstallProgressReport(trackedAppId, percent = 0, failed = true, reason = reason))
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Failed to report install failure", e)
    }
}

/**
 * Reports {packageName, label} for every app [AppEnforcer] is actually willing to suspend/hide,
 * so the admin site's allowlist checkboxes exactly match what checking one of them can affect -
 * see [controllablePackages] for why this is neither the launcher's own `Application.apps` list
 * (excludes already-hidden apps, a permanent lockout) nor a raw unfiltered PackageManager query
 * (would include core OS packages unsafe to ever suspend).
 */
private fun collectInstalledApps(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val logoSources = mutableListOf<com.kidslauncher.mdm.appdisplay.AppLogos.Source>()
    val apps = controllablePackages(pm)
        .filter { it != context.packageName }
        .mapNotNull { packageName ->
            try {
                // Same MATCH_UNINSTALLED_PACKAGES requirement as controllablePackages() - flags=0
                // throws NameNotFoundException for a hidden package just like it gets silently
                // excluded from getInstalledApplications(0), which would otherwise drop any
                // currently-unchecked app right back out of this report.
                // One read for the app, its version (2026-10-25: the installed versionCode per catalog app) and its
                // requested permissions (design 68 §3.3: the camera and special accesses it declares).
                val pkg = pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of((PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.GET_PERMISSIONS).toLong()),
                )
                val info = pkg.applicationInfo
                    ?: pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
                InstalledApp(
                    packageName = packageName,
                    label = pm.getApplicationLabel(info).toString(),
                    preinstalled = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    installer = installerOf(pm, packageName),
                    versionCode = pkg.longVersionCode,
                    versionName = com.kidslauncher.mdm.server.dto.installedVersionName(pkg.versionName),
                    access = AppAccessReader.report(context, pkg),
                    otherSigner = com.kidslauncher.mdm.server.dto.otherSignerOf(
                        packageName,
                        installed = installed,
                        trusted = com.kidslauncher.mdm.music.trustedMusicNames(com.kidslauncher.mdm.BuildConfig.DEBUG),
                    ) { com.kidslauncher.mdm.music.MusicTrust.signerMatches(context, it) },
                ).withInstallState(installed, failed = packageName in lastEnableFailed).also {
                    logoSources += com.kidslauncher.mdm.appdisplay.AppLogos.Source(
                        packageName, pkg.longVersionCode, pkg.lastUpdateTime, info,
                    )
                }
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
        .distinctBy { it.packageName }
    // Design 87 §3: each app's logo and Automatic tile (87b) hashes, drawn just before the report (at most 1.5 s; never
    // throws).
    return withLogos(apps, com.kidslauncher.mdm.appdisplay.AppLogos.refresh(context, logoSources.distinctBy { it.packageName }))
}

/** Who installed [packageName] (`com.android.vending` = Play), or `null` if unknown. */
/** [PhonePackage] for [packageName]: `MATCH_UNINSTALLED_PACKAGES` so a hidden app counts, then
 * `FLAG_INSTALLED` for this user; only `NameNotFoundException` says "missing". */
private fun phonePackage(pm: PackageManager, packageName: String): PhonePackage = try {
    val info = pm.getPackageInfo(
        packageName,
        PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
    )
    val installed = info.applicationInfo?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
    when (installed) {
        false -> PhonePackage.Missing
        true -> PhonePackage.Installed(info.longVersionCode)
        null -> PhonePackage.Unknown
    }
} catch (e: PackageManager.NameNotFoundException) {
    PhonePackage.Missing
} catch (e: Exception) {
    PhonePackage.Unknown
}

private fun installerOf(pm: PackageManager, packageName: String): String? = try {
    pm.getInstallSourceInfo(packageName).installingPackageName
} catch (e: Exception) {
    null
}

/** A 5xx from the policy endpoint: the server is up but couldn't build this device's policy
 * (kid-phone-server answers 500 rather than a default) - reported as `server_error`. */
private val POLICY_SERVER_ERROR = FreshDecode.Failed("server error")

/** `null` when the server couldn't be reached (or answered a non-5xx error), [POLICY_SERVER_ERROR]
 * (compared by identity) on a 5xx, otherwise the decoded body or why it didn't decode. Doesn't
 * cache anything - only an accepted policy is cached, see [storeAcceptedPolicy]. Design 95 §3.5: a `304` for the
 * kept body is that body ([fetchRevalidated]); [onServed] gets the body that was decoded. */
private suspend fun fetchPolicy(
    api: MdmApi,
    etags: PolicyEtagStore,
    owner: PolicyOwner,
    onServed: (ServedPolicy) -> Unit,
    onResponse: (okhttp3.Response) -> Unit = {},
): FreshDecode? {
    return try {
        fetchRevalidated({ api.getPolicy(it) }, etags, owner, POLICY_SERVER_ERROR, { Log.w(LOG_TAG, it) }, onServed, onResponse)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Policy fetch failed, falling back to cache", e)
        null
    }
}

/** Caches an accepted policy, its [LastEnforcedPlan], the "a policy has been applied" flag, the
 * "this phone has had time rules" flag ([judgeFresh]), the DNS upstream prefs (the provider and
 * `dns_upstream_custom`, design 36 §5.1) and the
 * call prefs ([callPrefsUpdate]: `calls_managed_last` only from a sent `call_policy`, and the last
 * managed call rules) in one synchronous `commit()` - they must never disagree, and the generated
 * preference setters only `apply()` asynchronously (see CLAUDE.md on writes racing a process death). */
private fun storeAcceptedPolicy(context: Context, policy: PolicyResponse): Unit = synchronized(POLICY_CACHE_LOCK) {
    val keys = LauncherPreferences.mdm().keys()
    val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
        .putString(keys.kidModePolicy(), ServerJson.encodeToString(PolicyResponse.serializer(), policyToCache(policy)))
        .putBoolean(keys.policyEverApplied(), true)
        .putString(keys.lastEnforcedPlan(), LastEnforcedPlan.encode(LastEnforcedPlan.of(policy)))
    if (policy.timePolicy != null) editor.putBoolean(keys.timePolicySeen(), true)
    if (policy.callPolicy?.hasChannelModes == true) editor.putBoolean(keys.channelModesSeen(), true)
    // Design 97 D7: the kid's Mobildata switch hidden resets it to On.
    if (policy.quickControlsMask and QuickControlFeature.MOBILE_DATA == 0L) editor.putBoolean(keys.kidMobileOff(), false)
    // What KidVpnService forwards to (it never fetches policy itself): the provider, and the
    // parent's own servers or none (design 36 §5.1) - with the policy, so they never disagree.
    editor.putString(keys.dnsUpstreamProvider(), policy.dnsUpstreamProvider)
    val custom = customUpstreamPref(policy.dnsUpstream)
    if (custom != null) editor.putString(keys.dnsUpstreamCustom(), custom) else editor.remove(keys.dnsUpstreamCustom())
    callPrefsUpdate(policy)?.let { update ->
        editor.putBoolean(keys.callsManagedLast(), update.callsManagedLast)
        if (update.lastCallRules != null) {
            editor.putString(keys.lastCallRules(), update.lastCallRules)
        } else {
            editor.remove(keys.lastCallRules())
        }
    }
    val ok = editor.commit()
    // A failed cache write is the storage-full flag too (`time_state.storage_full`).
    StorageWrites.record(StorageWrites.Kind.POLICY_CACHE, ok)
    if (!ok) Log.w(LOG_TAG, "Failed to cache the accepted policy")
    EnrolmentWitness.recordPolicyApplied(context, LauncherPreferences.mdm().serverUrl())
}

/** Gate rc.4 finding 2 ([enrolmentRestoredBySync]): `enrolled` back on disk at once (the generated setter only
 * `apply()`s), and an open Koble til closes. The witness already says enrolled; the key, the token and the rest stay. */
private fun restoreEnrolled() {
    val mdm = LauncherPreferences.mdm()
    if (!LauncherPreferences.getSharedPreferences().edit().putBoolean(mdm.keys().enrolled(), true).commit()) {
        Log.w(LOG_TAG, "The restored enrolled flag wasn't committed")
        return
    }
    Log.i(LOG_TAG, "Enrolment restored: the adopted key synced with the witnessed server")
    com.kidslauncher.mdm.setup.ConnectActivity.enrolmentRestored()
}

/** Guards the cached policy blob's writes (design 24b §2). */
internal val POLICY_CACHE_LOCK = Any()

/**
 * The last accepted policy, straight from the local cache - no network call. Feed it to
 * [choosePolicy] (or use [currentPolicyDecision]): a [CachedPolicy.Corrupt] (or
 * [CachedPolicy.Absent] on a phone that has had a policy) means "enforce the last-enforced plan",
 * never "no restrictions".
 */
fun cachedPolicy(): CachedPolicy {
    val raw = LauncherPreferences.mdm().kidModePolicy()
    // One decode per cached string (design 16c): the start-up path - the time-rule re-check, the
    // screen-time timer, the boundary alarm, Home - decoded the same JSON several times on the main
    // thread before the lock was up. The DTOs are immutable, so the copy is shared.
    val decoded = cachedPolicyMemo?.takeIf { it.raw == raw }?.decoded ?: decodeCached(raw).also { cached ->
        if (cached is CachedPolicy.Corrupt) Log.w(LOG_TAG, "Cached policy doesn't decode: ${cached.error}")
        cachedPolicyMemo = CachedPolicyMemo(raw, cached)
    }
    // A saved copy without an app list on a managed phone counts as unreadable (judgeCached); the plan is read only then.
    if (decoded !is CachedPolicy.Ok) return decoded
    val mdm = LauncherPreferences.mdm()
    val plan = if (decoded.policy.allowlist == null) lastEnforcedPlan() else null
    return judgeCached(decoded, everManaged(mdm.policyEverApplied(), EnrolmentWitness.policyAppliedNow()), plan, mdm.callsManagedLast())
}

private class CachedPolicyMemo(val raw: String?, val decoded: CachedPolicy)

@Volatile
private var cachedPolicyMemo: CachedPolicyMemo? = null

/** The [LastEnforcedPlan] stored with the last accepted policy, or `null` if missing/unreadable. */
fun lastEnforcedPlan(): LastEnforcedPlan? = LastEnforcedPlan.decode(LauncherPreferences.mdm().lastEnforcedPlan())

/** What to enforce right now without a network call: the cache, the last-enforced plan, or
 * (never-managed phone) nothing. */
fun currentPolicyDecision(): PolicyToApply =
    choosePolicy(null, cachedPolicy(), everManaged(LauncherPreferences.mdm().policyEverApplied(), EnrolmentWitness.policyAppliedNow()), lastEnforcedPlan())

/** Re-applies enforcement off the main thread after the schedule lock changed - see
 * [reevaluateLockReasonFromCache]. */
private val scheduleScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

/**
 * Re-checks the time-rule lock against the last-cached policy and the device's own clock - no
 * network call, so it works offline and doesn't wait for the next sync. Called by
 * [com.kidslauncher.mdm.timerules.TimeRulesRuntime.recheck] (the boundary alarm, time/zone change,
 * boot, screen on, the budget running out) and by Home/the lock screen when they come to the
 * front. When the lock changed - its reason, rules, usable apps or calls ([key]) - or the last
 * apply didn't enforce it (failed, process died, none ran yet: QA step 4 #10), [AppEnforcer.apply]
 * runs again in the background: the lock suspends every app but ours, the system dialer and the
 * lock's usable apps, and its end releases them (qa-security P0 #3). Returns the new reason if it
 * changed, `null` otherwise.
 */
fun reevaluateLockReasonFromCache(context: Context, snapshot: TimeRulesRuntime.Snapshot? = null): LockReason? {
    val mdm = LauncherPreferences.mdm()
    // Design r13 §1.4: `recheck` hands in its one snapshot (the same policy and override state); everyone else gets one here.
    val lock = snapshot?.lock ?: TimeRulesRuntime.currentLock(
        context,
        currentPolicyDecision().policy,
        OfflineOverride.isActive() || RestrictionsPause.isActive(),
    )
    val reason = lock.reason
    val key = lock.key()
    val changed = mdm.lockReason() != reason
    val keyChanged = mdm.lockKey() != key
    // Play (handy step 7): install mode starting/ending, the update window opening at screen-off
    // or closing at screen-on re-apply the plan the same way.
    val play = PlayRuntime.state(context)
    val enforcedPlay = AppEnforcer.lastEnforcedPlayState
    val playChanged = enforcedPlay?.key() != play.key()
    if (!changed && !keyChanged && AppEnforcer.lastEnforcedLockKey == key && !playChanged) return null
    if (changed) mdm.lockReason(reason)
    if (keyChanged) mdm.lockKey(key)
    val installModeEnded = (enforcedPlay?.installMode == true && !play.installMode) ||
        (enforcedPlay?.auroraMode == true && !play.auroraMode)
    val appContext = context.applicationContext
    scheduleScope.launch {
        try {
            AppEnforcer.applyCurrent(appContext)
            // The Play state may have moved while that apply ran (screen on right after screen
            // off in the update window): apply again until what's enforced is what's current,
            // so the window really ends at once on screen-on.
            var tries = 0
            while (tries++ < 3 && AppEnforcer.lastEnforcedPlayState?.key() != PlayRuntime.state(appContext).key()) {
                AppEnforcer.applyCurrent(appContext)
            }
            if (installModeEnded) PlayRuntime.onInstallModeEnded(appContext)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Re-applying enforcement after a lock change failed", e)
        }
    }
    return if (changed) reason else null
}

// The periodic backstop sync used to be driven by a WorkManager OneTimeWorkRequest chain (each
// run rescheduling the next with a 5-minute delay) - confirmed live that this could go
// unexpectedly quiet for hours on an idle phone with the screen off, most likely Android's Doze/
// battery-optimization deferring the underlying JobScheduler dispatch, which WorkManager itself
// isn't exempt from. CommandListenerService already pays the cost of an always-on foreground
// service (exempt from Doze by design, that's the entire point of a foreground service) to hold
// its SSE connection open - it now also drives this periodic sync directly off its own timer
// instead, so there's no second, Doze-vulnerable scheduling mechanism to keep reliable.
