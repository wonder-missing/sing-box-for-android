package io.nekohasekai.sfa.activity

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityMarkTest {
    @Test
    fun `each lane has a distinct silhouette`() {
        val shapes = ActivityLane.entries.map { it.markShape() }
        assertEquals(ActivityLane.entries.size, shapes.toSet().size)
        assertEquals(ActivityMarkShape.CIRCLE, ActivityLane.SERVICE.markShape())
        assertEquals(ActivityMarkShape.DIAMOND, ActivityLane.NETWORK.markShape())
        assertEquals(ActivityMarkShape.DOWN_TRIANGLE, ActivityLane.CONNECTION.markShape())
        assertEquals(ActivityMarkShape.UP_TRIANGLE, ActivityLane.TAILSCALE.markShape())
        assertEquals(ActivityMarkShape.VERTICAL_BAR, ActivityLane.POWER.markShape())
        assertEquals(ActivityMarkShape.HORIZONTAL_BAR, ActivityLane.TELEMETRY.markShape())
        assertEquals(ActivityMarkShape.SQUARE, ActivityLane.SUBSCRIPTION.markShape())
        assertEquals(ActivityMarkShape.RIGHT_TRIANGLE, ActivityLane.GROUP.markShape())
        assertEquals(ActivityMarkShape.PLUS, ActivityLane.VERSION.markShape())
        assertEquals(ActivityMarkShape.CROSS, ActivityLane.SYSTEM.markShape())
    }

    @Test
    fun `subscription note names only the non-red marks in view`() {
        val changed = event(ActivityTypes.PROFILE_UPDATE, changed = true, ok = true)
        val unchanged = event(ActivityTypes.PROFILE_UPDATE, changed = false, ok = true)
        val failed = event(ActivityTypes.PROFILE_UPDATE, changed = true, ok = false)
        val switched = event(ActivityTypes.PROFILE_SWITCH, changed = null, ok = null)
        assertEquals(SubscriptionMarkNote.NONE, subscriptionMarkNote(listOf(unchanged, failed)))
        assertEquals(SubscriptionMarkNote.CHANGED, subscriptionMarkNote(listOf(changed, failed)))
        assertEquals(SubscriptionMarkNote.SWITCHED, subscriptionMarkNote(listOf(switched)))
        assertEquals(
            SubscriptionMarkNote.CHANGED_OR_SWITCHED,
            subscriptionMarkNote(listOf(changed, switched)),
        )
    }

    private fun event(type: String, changed: Boolean?, ok: Boolean?) = ActivityEvent(
        ts = 1L,
        lane = ActivityLane.SUBSCRIPTION,
        type = type,
        changed = changed,
        ok = ok,
    )
}
