package com.suraj.universaldownloader.core.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadStateMachineTest {
    @Test
    fun `valid lifecycle transitions succeed`() {
        DownloadStateMachine.requireTransition(DownloadState.PENDING, DownloadState.RESOLVING)
        DownloadStateMachine.requireTransition(DownloadState.RESOLVING, DownloadState.READY)
        DownloadStateMachine.requireTransition(DownloadState.READY, DownloadState.DOWNLOADING)
        DownloadStateMachine.requireTransition(DownloadState.DOWNLOADING, DownloadState.RESOLVING)
        DownloadStateMachine.requireTransition(DownloadState.DOWNLOADING, DownloadState.VERIFYING)
        DownloadStateMachine.requireTransition(DownloadState.VERIFYING, DownloadState.COMPLETED)
    }

    @Test(expected = IllegalStateTransitionException::class)
    fun `completed item cannot transition back to downloading`() {
        DownloadStateMachine.requireTransition(DownloadState.COMPLETED, DownloadState.DOWNLOADING)
    }

    @Test(expected = IllegalStateTransitionException::class)
    fun `ambiguous item cannot transition directly to completed without verification`() {
        assertFalse(DownloadStateMachine.isValidTransition(DownloadState.AMBIGUOUS, DownloadState.COMPLETED))
        DownloadStateMachine.requireTransition(DownloadState.AMBIGUOUS, DownloadState.COMPLETED)
    }

    @Test
    fun `paused and failed items can recover to ready or pending`() {
        assertTrue(DownloadStateMachine.isValidTransition(DownloadState.PAUSED, DownloadState.READY))
        assertTrue(DownloadStateMachine.isValidTransition(DownloadState.FAILED, DownloadState.PENDING))
        assertTrue(DownloadStateMachine.isValidTransition(DownloadState.AMBIGUOUS, DownloadState.READY))
    }
}
