package com.kidslauncher.mdm.logins

import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsService
import androidx.browser.customtabs.CustomTabsSessionToken

/**
 * Design 119b D1-D2: a Custom Tabs provider that serves nothing, so an app that looks for any provider (Vipps's BankID)
 * finds Vibb One while Chrome is hidden, and its tab - `setPackage(Vibb One)` - meets the link gate. Enabled by the apply
 * with the gate, only while the login role is on, no pause or override and no login window open ([customTabsStubOn],
 * `LinkGateRuntime.afterLoop`; the window's opening and end switch it too, revision 3). Every answer is a constant: it never binds Chrome's service, starts nothing and keeps no `Intent`
 * (proxying to Chrome would let any app drive Chrome's session outside a window); the stub reads none of the caller's
 * bundles (androidx reads the session id). androidx keeps one death recipient per session, so the stub runs in its own
 * process `:cts` (code QA L1: never next to the device owner; `Application.onCreate` returns at once there). Prefetch,
 * engagement signals and Auth Tab sessions keep androidx's defaults. Each member is a one-line constant override
 * (`LoginManifestTest`).
 */
class CustomTabsStub : CustomTabsService() {
    override fun warmup(flags: Long): Boolean = true

    /** Accepted, ignored: a caller that needs a session gets one, and its tab then names Vibb One's package. */
    override fun newSession(sessionToken: CustomTabsSessionToken): Boolean = true

    /** No prefetch: a lookup must not load a page. */
    override fun mayLaunchUrl(sessionToken: CustomTabsSessionToken, url: Uri?, extras: Bundle?, otherLikelyBundles: List<Bundle>?): Boolean = false

    override fun extraCommand(commandName: String, args: Bundle?): Bundle? = null

    override fun updateVisuals(sessionToken: CustomTabsSessionToken, bundle: Bundle?): Boolean = false

    override fun requestPostMessageChannel(sessionToken: CustomTabsSessionToken, postMessageOrigin: Uri): Boolean = false

    override fun postMessage(sessionToken: CustomTabsSessionToken, message: String, extras: Bundle?): Int = RESULT_FAILURE_DISALLOWED

    override fun validateRelationship(sessionToken: CustomTabsSessionToken, relation: Int, origin: Uri, extras: Bundle?): Boolean = false

    override fun receiveFile(sessionToken: CustomTabsSessionToken, uri: Uri, purpose: Int, extras: Bundle?): Boolean = false
}
