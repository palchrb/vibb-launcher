package me.vibb.music.sonos

import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Test

class FailureReasonTest {
    @Test fun upnpFaultNamesItsCode() {
        assertEquals("upnp fault 714", failureReason(UpnpFault(714, null)))
        assertEquals("upnp fault 714 (Illegal MIME-Type)", failureReason(UpnpFault(714, "Illegal MIME-Type")))
        assertEquals("upnp fault ?", failureReason(UpnpFault(null, "")))
    }

    @Test fun aLongDescriptionIsLeftOut() {
        assertEquals("upnp fault 500", failureReason(UpnpFault(500, "x".repeat(41))))
    }

    @Test fun unreachableNamesAPlatformCauseNeverTheMessage() {
        val cause = SocketTimeoutException("timeout to 192.168.1.20")
        assertEquals("unreachable (SocketTimeoutException)", failureReason(SpeakerUnreachable("SocketTimeoutException: 192.168.1.20", cause)))
        assertEquals("unreachable", failureReason(SpeakerUnreachable("192.168.1.20 refused")))
    }

    @Test fun ourOwnCauseIsNotNamed() {
        assertEquals("unreachable", failureReason(SpeakerUnreachable("x", UnknownUid("RINCON_1"))))
    }

    @Test fun otherSonosErrorsAndPlatformExceptions() {
        assertEquals("unknown speaker", failureReason(UnknownUid("RINCON_1")))
        assertEquals("sonos error", failureReason(SonosException("boom")))
        assertEquals("IllegalStateException", failureReason(IllegalStateException("x")))
        assertEquals("app error", failureReason(me.vibb.music.media.SealLostException("x")))
        assertEquals("storytel unavailable login_failed", failureReason(StorytelUnavailable("login_failed")))
        assertEquals("share refused", failureReason(ShareRefused("x")))
        assertEquals("not in queue", failureReason(NotInQueue("x")))
    }
}
