package com.kidslauncher.mdm.follow

import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.dto.FOLLOW_BODY_MAX
import com.kidslauncher.mdm.server.dto.FOLLOW_LATE_HOURS
import com.kidslauncher.mdm.server.dto.FOLLOW_MAX_FIXES
import com.kidslauncher.mdm.server.dto.FOLLOW_MINUTES
import com.kidslauncher.mdm.server.dto.FollowAnswer
import com.kidslauncher.mdm.server.dto.FollowBatch
import com.kidslauncher.mdm.server.dto.LocationFollow
import com.kidslauncher.mdm.server.dto.LocationPolicy
import com.kidslauncher.mdm.server.dto.LocationReport
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 167 §3: the launcher's side of `contracts/core/location_follow.json` - the policy's piece (absent without a
 * session), a batch as the phone encodes it, each answer, and the limits both sides keep. */
class LocationFollowContractTest {
    private val contract = ServerJson.parseToJsonElement(
        javaClass.classLoader!!.getResource("location_follow.json")!!.readText(),
    ).jsonObject

    @Test
    fun `the policy's piece, and none without a session`() {
        val policy = ServerJson.decodeFromJsonElement(LocationPolicy.serializer(), contract.getValue("policy"))
        assertEquals(LocationFollow(41, 1798790400000), policy.follow)
        val none = ServerJson.decodeFromJsonElement(LocationPolicy.serializer(), contract.getValue("policy_none"))
        assertNull(none.follow)
    }

    @Test
    fun `a batch encodes as the contract's, every key sent`() {
        val batch = FollowBatch(
            session = 41,
            fixes = listOf(
                LocationReport(0.0012, 0.0021, 8.0f, "2027-01-01T12:00:15.000Z", provider = "fused", ageMs = 31000),
                LocationReport(0.0013, 0.0022, 6.0f, "2027-01-01T12:00:30.000Z", provider = "gps", ageMs = 16000),
            ),
            searching = false,
        )
        assertEquals(contract.getValue("batch"), ServerJson.encodeToJsonElement(FollowBatch.serializer(), batch))
        val searching = FollowBatch(41, emptyList(), searching = true)
        assertEquals(contract.getValue("batch_searching"), ServerJson.encodeToJsonElement(FollowBatch.serializer(), searching))
    }

    @Test
    fun `the answers and the limits`() {
        assertEquals(FollowAnswer("on", 1798790400000), ServerJson.decodeFromJsonElement(FollowAnswer.serializer(), contract.getValue("answer_on")))
        assertEquals(FollowAnswer("over"), ServerJson.decodeFromJsonElement(FollowAnswer.serializer(), contract.getValue("answer_over")))
        val limits = contract.getValue("limits").jsonObject
        assertEquals(FOLLOW_MINUTES, limits.getValue("minutes").jsonArray.map { it.jsonPrimitive.int })
        assertEquals(FOLLOW_MAX_FIXES, limits.getValue("max_fixes").jsonPrimitive.int)
        assertEquals(FOLLOW_BODY_MAX, limits.getValue("body_max").jsonPrimitive.int)
        assertEquals(FOLLOW_LATE_HOURS, limits.getValue("late_hours").jsonPrimitive.int)
        // 20 fixes of the longest shape fit in the body the server takes.
        val widest = LocationReport(-89.123456789, -179.123456789, 9999.5f, "2027-01-01T12:00:15.123Z", "vibb_apple", true, 86_400_000L, "gnss")
        val body = ServerJson.encodeToString(FollowBatch.serializer(), FollowBatch(Long.MAX_VALUE, List(FOLLOW_MAX_FIXES) { widest }, false))
        assertTrue("${body.length}", body.toByteArray().size < FOLLOW_BODY_MAX)
    }
}
