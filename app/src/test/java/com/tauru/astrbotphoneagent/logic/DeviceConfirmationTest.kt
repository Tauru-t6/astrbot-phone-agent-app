package com.tauru.astrbotphoneagent.logic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A task the user already approved must not trigger a second dialog on the phone. */
class DeviceConfirmationTest {
    private fun envelope(action: String, dangerous: Boolean = false, approved: Boolean? = null) =
        CommandEnvelope(commandId = "c-test", action = action, createdAtEpochSec = 1000.0,
            deadline = 60, dangerous = dangerous, humanApproved = approved)

    @Test fun approvedSuspendAndRestoreSkipTheDialogWhenTheServerSaysSo() {
        for (action in SERVER_PREAPPROVABLE_ACTIONS)
            assertFalse(action, needsDeviceConfirmation(envelope(action, approved = true), emptySet()))
    }

    @Test fun suspendStillAsksWithoutAnExplicitApproval() {
        // unsuspend_app is not a dangerous action to begin with; only suspend_app
        // relies on the flag to skip its dialog.
        for (action in SERVER_PREAPPROVABLE_ACTIONS.intersect(DANGEROUS_ACTIONS)) {
            // An older plugin sends no approval flag at all: the action keeps the dialog.
            assertTrue(action, needsDeviceConfirmation(envelope(action), emptySet()))
            assertTrue(action, needsDeviceConfirmation(envelope(action, dangerous = true), emptySet()))
            assertTrue(action, needsDeviceConfirmation(envelope(action, approved = false), emptySet()))
            assertTrue(action, needsDeviceConfirmation(envelope(action, approved = null), emptySet()))
        }
    }

    @Test fun noOtherDangerousActionCanBeLiftedByTheServer() {
        for (action in DANGEROUS_ACTIONS - SERVER_PREAPPROVABLE_ACTIONS) {
            assertTrue(action, needsDeviceConfirmation(envelope(action, approved = true), emptySet()))
            assertTrue(action, needsDeviceConfirmation(envelope(action, dangerous = true, approved = true), emptySet()))
        }
    }

    @Test fun theUsersOwnAutoApproveSettingStillApplies() {
        assertTrue(needsDeviceConfirmation(envelope("tap", dangerous = true), emptySet()))
        assertFalse(needsDeviceConfirmation(envelope("tap", dangerous = true), setOf("tap")))
    }
}
