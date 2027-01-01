package com.example.vanish.call

/**
 * Decides what to do with an incoming call offer while something else may be going on.
 *
 * The hard case is two people calling each other at the same moment ("glare"). Both phones then know both calls
 * and must, without talking to each other, pick the same one: a voice call beats a video call (nobody's camera is
 * used without them choosing it), otherwise the lower call ID wins. The phone whose call lost answers the other
 * call by itself, because its user already chose to talk to exactly this person.
 *
 * Pure Kotlin, so every order of events can be tested.
 */
object CallGlare {
    enum class Phase { CALLING, RINGING, IN_CALL }

    enum class Decision {
        /** Nothing going on: ring. */
        RING,
        /** Both called each other and theirs wins: drop ours and answer theirs. */
        ANSWER_NOW,
        /** Both called each other and ours wins: keep waiting, they will answer. */
        KEEP_MINE,
        /** Same person starts over after their old call broke off: end the old call and ring. */
        REPLACE_AND_RING,
        /** Talking to, or being called by, someone else. */
        BUSY,
        /** Repeated or outdated signal. */
        IGNORE
    }

    /**
     * @param offerMayHaveArrived whether the other phone could have received our offer. If it certainly has not,
     *   their call has no rival.
     * @param lastPeerSignalAt the other phone's own time on the latest signal that belongs to the current call.
     */
    data class Current(
        val phase: Phase,
        val callId: String,
        val peerId: String,
        val mediaType: String,
        val offerMayHaveArrived: Boolean = false,
        val lastPeerSignalAt: Long = 0L
    )

    fun decide(current: Current?, callId: String, peerId: String, mediaType: String, timestamp: Long): Decision = when {
        current == null -> Decision.RING
        current.callId == callId -> Decision.IGNORE
        current.peerId != peerId -> Decision.BUSY
        current.phase == Phase.CALLING -> when {
            current.mediaType != mediaType -> if (mediaType == "audio") Decision.ANSWER_NOW else Decision.KEEP_MINE
            !current.offerMayHaveArrived || callId < current.callId -> Decision.ANSWER_NOW
            else -> Decision.KEEP_MINE
        }
        // An offer from before the current call was agreed is just a late loser of the same collision.
        timestamp > current.lastPeerSignalAt -> Decision.REPLACE_AND_RING
        else -> Decision.IGNORE
    }

    /** Answering without asking is only fine if it uses nothing the user didn't already choose. */
    fun mayAnswerForUser(chosenMediaType: String, offeredMediaType: String): Boolean =
        offeredMediaType == "audio" || chosenMediaType == "video"
}
