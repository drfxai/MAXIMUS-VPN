package com.example.vpn.safety

import com.example.data.model.OperationalMode

/**
 * No silent release (issue #463, build 222). Pure.
 *
 * Build 222: a session the user connected was verified, later failed over, and when the failover's own attempt ended
 * FAILED the traffic block was released without a word: the failover attempt ran in the same service and inherited
 * `userSession = true`, so [FailClosedPolicy.mayReleaseAfterFailedConnect] treated it as the user's own failed Connect.
 * Apps then used the line directly while the user believed the VPN still protected them.
 *
 * The old release (Daily mode, Kill Switch off, the user's own Connect that never worked) is kept for a Connect that
 * never carried verified traffic and was not started by the failover. Otherwise, where the old rule would have released
 * the block, it is held and the user is told at once with a high-priority notification offering "Keep rescuing" and
 * "Block traffic" ([Decision.WARN_AND_HOLD]). Modes and the Kill Switch that already keep the block keep it.
 */
object UnprotectedWarning {
    enum class Decision {
        /** No traffic block was requested: nothing to release or hold. */
        NO_BLOCK,
        /** The user's own Connect that never worked, Daily mode, Kill Switch off: released as before (and said so). */
        RELEASE,
        /** The Kill Switch, the mode or an automatic start keeps the block (unchanged). */
        KEEP_BLOCK,
        /** The old rule would have released it silently: the block is held and the user is asked. */
        WARN_AND_HOLD
    }

    /** What the user picked on the warning. */
    enum class Choice {
        /** Start a new rescue search now; the block stays meanwhile. */
        KEEP_RESCUING,
        /** Stop the automatic rescue; the block stays until the user connects or disconnects. */
        BLOCK_TRAFFIC
    }

    /**
     * Whether a failed attempt counts as the user's own Connect for the release rule: only when the user started the
     * session ([userSession]) and the failover did not start this attempt ([failoverStarted]).
     */
    fun startedByUser(userSession: Boolean, failoverStarted: Boolean): Boolean = userSession && !failoverStarted

    fun decide(
        protectionRequested: Boolean,
        userSession: Boolean,
        failoverStarted: Boolean,
        verifiedThisConnect: Boolean,
        mode: OperationalMode,
        killSwitchEnabled: Boolean
    ): Decision {
        if (!protectionRequested) return Decision.NO_BLOCK
        val oldRuleReleases = FailClosedPolicy.mayReleaseAfterFailedConnect(userSession, mode, killSwitchEnabled)
        if (!oldRuleReleases) return Decision.KEEP_BLOCK
        return if (failoverStarted || verifiedThisConnect) Decision.WARN_AND_HOLD else Decision.RELEASE
    }

    /** Whether the block may be released now (never for [Decision.WARN_AND_HOLD]). */
    fun releases(d: Decision): Boolean = d == Decision.RELEASE

    const val TITLE = "VPN protection lost"
    const val TEXT = "The connection stopped and no working path was found. Traffic stays blocked so nothing leaves " +
        "unprotected. Keep rescuing, or block traffic until you connect again."
}
