package com.suraj.universaldownloader.core.model

enum class DownloadState {
    PENDING,
    RESOLVING,
    READY,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    FAILED,
    AMBIGUOUS,
    CANCELLED,
    ;

    val isActive: Boolean
        get() = this == RESOLVING || this == DOWNLOADING || this == VERIFYING

    val isQueuedOrActive: Boolean
        get() = this == PENDING || this == RESOLVING || this == READY || this == DOWNLOADING || this == VERIFYING

    val isTerminal: Boolean
        get() = this == COMPLETED

    val canPause: Boolean
        get() = this == PENDING || this == RESOLVING || this == READY || this == DOWNLOADING

    val canResume: Boolean
        get() = this == PAUSED

    val canRetry: Boolean
        get() = this == FAILED || this == AMBIGUOUS || this == CANCELLED

    val canCancel: Boolean
        get() = this != COMPLETED && this != CANCELLED
}

class IllegalStateTransitionException(
    val from: DownloadState,
    val to: DownloadState,
    reason: String? = null,
) : IllegalStateException(
    buildString {
        append("Invalid download state transition: $from -> $to")
        if (!reason.isNullOrBlank()) append(" ($reason)")
    },
)

object DownloadStateMachine {
    private val validTransitions: Map<DownloadState, Set<DownloadState>> = mapOf(
        DownloadState.PENDING to setOf(
            DownloadState.RESOLVING,
            DownloadState.READY,
            DownloadState.PAUSED,
            DownloadState.FAILED,
            DownloadState.CANCELLED,
        ),
        DownloadState.RESOLVING to setOf(
            DownloadState.READY,
            DownloadState.PAUSED,
            DownloadState.FAILED,
            DownloadState.AMBIGUOUS,
            DownloadState.CANCELLED,
        ),
        DownloadState.READY to setOf(
            DownloadState.DOWNLOADING,
            DownloadState.RESOLVING,
            DownloadState.PAUSED,
            DownloadState.FAILED,
            DownloadState.CANCELLED,
        ),
        DownloadState.DOWNLOADING to setOf(
            DownloadState.PAUSED,
            DownloadState.VERIFYING,
            DownloadState.RESOLVING, // link expiration refresh
            DownloadState.FAILED,
            DownloadState.AMBIGUOUS,
            DownloadState.CANCELLED,
        ),
        DownloadState.PAUSED to setOf(
            DownloadState.PENDING,
            DownloadState.RESOLVING,
            DownloadState.READY,
            DownloadState.CANCELLED,
        ),
        DownloadState.VERIFYING to setOf(
            DownloadState.COMPLETED,
            DownloadState.FAILED,
            DownloadState.AMBIGUOUS,
            DownloadState.CANCELLED,
        ),
        DownloadState.FAILED to setOf(
            DownloadState.PENDING,
            DownloadState.RESOLVING,
            DownloadState.READY,
            DownloadState.CANCELLED,
        ),
        DownloadState.AMBIGUOUS to setOf(
            DownloadState.PENDING,
            DownloadState.RESOLVING,
            DownloadState.READY,
            DownloadState.FAILED,
            DownloadState.CANCELLED,
        ),
        DownloadState.CANCELLED to setOf(
            DownloadState.PENDING,
            DownloadState.READY,
        ),
        DownloadState.COMPLETED to emptySet(),
    )

    fun isValidTransition(from: DownloadState, to: DownloadState): Boolean =
        to in (validTransitions[from] ?: emptySet())

    fun requireTransition(from: DownloadState, to: DownloadState, reason: String? = null) {
        if (!isValidTransition(from, to)) {
            throw IllegalStateTransitionException(from, to, reason)
        }
    }
}
