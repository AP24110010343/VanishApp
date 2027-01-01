package com.example.vanish.call

import com.example.vanish.call.CallGlare.Current
import com.example.vanish.call.CallGlare.Decision
import com.example.vanish.call.CallGlare.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class CallGlareTest {
    private fun calling(id: String, media: String = "audio", arrived: Boolean = true) =
        Current(Phase.CALLING, id, "peer", media, arrived)

    private fun decide(current: Current?, id: String, peer: String = "peer", media: String = "audio", at: Long = 100L) =
        CallGlare.decide(current, id, peer, media, at)

    @Test
    fun idlePhoneRings() = assertEquals(Decision.RING, decide(null, "a"))

    @Test
    fun bothPhonesPickTheSameCall() {
        for (mediaA in listOf("audio", "video")) for (mediaB in listOf("audio", "video")) {
            for ((idA, idB) in listOf("aaa" to "bbb", "bbb" to "aaa", "Zz" to "aa", "_x" to "-x")) {
                val onA = decide(calling(idA, mediaA), idB, media = mediaB)
                val onB = decide(calling(idB, mediaB), idA, media = mediaA)
                assertEquals(setOf(Decision.ANSWER_NOW, Decision.KEEP_MINE), setOf(onA, onB))
            }
        }
    }

    @Test
    fun voiceAlwaysBeatsVideo() {
        assertEquals(Decision.KEEP_MINE, decide(calling("z", "audio"), "a", media = "video"))
        assertEquals(Decision.ANSWER_NOW, decide(calling("a", "video"), "z", media = "audio"))
        assertFalse(CallGlare.mayAnswerForUser("audio", "video"))
        assertTrue(CallGlare.mayAnswerForUser("video", "audio"))
        assertTrue(CallGlare.mayAnswerForUser("video", "video"))
    }

    @Test
    fun callThatNeverArrivedHasNoClaim() =
        assertEquals(Decision.ANSWER_NOW, decide(calling("a", arrived = false), "z"))

    @Test
    fun someoneElseGetsBusyInEveryPhase() = Phase.values().forEach {
        assertEquals(Decision.BUSY, decide(Current(it, "a", "peer", "audio", true), "0", peer = "other"))
    }

    @Test
    fun repeatedOfferIsIgnoredInEveryPhase() = Phase.values().forEach {
        assertEquals(Decision.IGNORE, decide(Current(it, "a", "peer", "audio", true), "a"))
    }

    @Test
    fun redialReplacesABrokenCallButALateOfferDoesNot() {
        val current = Current(Phase.IN_CALL, "a", "peer", "audio", true, lastPeerSignalAt = 50L)
        assertEquals(Decision.REPLACE_AND_RING, decide(current, "b", at = 60L))
        assertEquals(Decision.IGNORE, decide(current, "b", at = 50L))
        assertEquals(Decision.IGNORE, decide(current, "b", at = 40L))
    }

    // ------------------------------------------------------------------
    // Two model phones calling each other over an unreliable relay, following the same steps as CallManager.
    // ------------------------------------------------------------------
    private class Signal(val at: Int, val order: Int, val kind: String, val id: String, val media: String, val sentAt: Int)

    private class Phone(val media: String, val startAt: Int, val onlineAt: Int) {
        lateinit var ownId: String
        var phase: Phase? = null
        var active: String? = null
        var arrived = false
        var lastPeerSignalAt = 0L
        var crossing: Signal? = null
        var ringing = false
        var cameraOnWithoutAsking = false
        val seen = HashSet<String>()
        val finished = HashSet<String>()
        val inbox = ArrayList<Signal>()
    }

    private fun simulate(random: Random): Pair<Phone, Phone> {
        val medias = listOf("audio", "video")
        val phones = List(2) {
            Phone(medias[random.nextInt(2)], random.nextInt(6), if (random.nextInt(3) == 0) random.nextInt(20) else 0)
        }
        phones[0].ownId = "id" + random.nextInt(1000)
        do phones[1].ownId = "id" + random.nextInt(1000) while (phones[1].ownId == phones[0].ownId)
        var order = 0

        fun send(from: Int, now: Int, kind: String, id: String, media: String = ""): Boolean {
            val target = phones[1 - from]
            if (now < target.onlineAt || now < phones[from].onlineAt) return false
            // Offers take the slower path through signature checks, so other signals can overtake them.
            val delay = 1 + random.nextInt(if (kind == "offer") 6 else 3)
            target.inbox.add(Signal(now + delay, order++, kind, id, media, now))
            return true
        }

        fun answer(me: Int, now: Int, offer: Signal) {
            val phone = phones[me]
            if (phone.active != null) {
                if (phone.arrived) send(me, now, "cancel", phone.active!!)
                phone.finished.add(phone.active!!)
            }
            if (!CallGlare.mayAnswerForUser(phone.media, offer.media)) phone.cameraOnWithoutAsking = true
            phone.active = offer.id
            phone.phase = Phase.IN_CALL
            phone.lastPeerSignalAt = offer.sentAt.toLong()
            phone.crossing = null
            phone.ringing = false
            send(me, now, "answer", offer.id)
        }

        for (now in 0..80) for (me in listOf(0, 1).shuffled(random)) {
            val phone = phones[me]
            if (now == phone.startAt && phone.active == null) {
                val waiting = phone.crossing
                if (phone.ringing && waiting != null) {
                    // Their call is ringing here already: calling back answers it, or lets the user decide on video.
                    if (CallGlare.mayAnswerForUser(phone.media, waiting.media)) answer(me, now, waiting)
                } else {
                    phone.active = phone.ownId
                    phone.phase = Phase.CALLING
                }
            }
            if (phone.phase == Phase.CALLING && !phone.arrived) {
                phone.arrived = send(me, now, "offer", phone.ownId, phone.media)
            }
            val due = phone.inbox.filter { it.at <= now }.sortedWith(compareBy({ it.at }, { it.order }))
            phone.inbox.removeAll(due.toSet())
            for (signal in due) when (signal.kind) {
                "offer" -> {
                    if (signal.id in phone.finished || !phone.seen.add(signal.id)) continue
                    val current = phone.active?.let {
                        Current(phone.phase!!, it, "peer", phone.media, phone.arrived, phone.lastPeerSignalAt)
                    }
                    when (CallGlare.decide(current, signal.id, "peer", signal.media, signal.sentAt.toLong())) {
                        Decision.RING -> {
                            phone.ringing = true
                            phone.crossing = signal
                        }
                        Decision.ANSWER_NOW -> answer(me, now, signal)
                        Decision.KEEP_MINE -> phone.crossing = signal
                        Decision.REPLACE_AND_RING -> throw AssertionError("a crossing call was taken for a redial")
                        Decision.BUSY -> throw AssertionError("busy between two people calling each other")
                        Decision.IGNORE -> Unit
                    }
                }
                "answer" -> if (signal.id == phone.active && phone.phase == Phase.CALLING) {
                    phone.phase = Phase.IN_CALL
                    phone.lastPeerSignalAt = signal.sentAt.toLong()
                    phone.crossing = null
                }
                "cancel" -> when {
                    signal.id == phone.active -> {
                        phone.active = null
                        phone.phase = null
                    }
                    phone.crossing?.id == signal.id -> {
                        phone.crossing = null
                        phone.ringing = false
                    }
                    else -> phone.finished.add(signal.id)
                }
            }
        }
        return phones[0] to phones[1]
    }

    @Test
    fun twoPeopleCallingEachOtherAlwaysEndUpInOneCall() {
        var connected = 0
        repeat(200_000) { seed ->
            val (a, b) = simulate(Random(seed.toLong()))
            assertFalse("seed $seed: camera without consent", a.cameraOnWithoutAsking || b.cameraOnWithoutAsking)
            // The only case left to the user: someone else's video call rings while they wanted voice.
            val userMustDecide = a.ringing || b.ringing
            if (!userMustDecide) {
                assertEquals("seed $seed", a.active, b.active)
                assertEquals("seed $seed", Phase.IN_CALL, a.phase)
                assertEquals("seed $seed", Phase.IN_CALL, b.phase)
                connected++
            } else {
                val ringer = if (a.ringing) a else b
                assertEquals("seed $seed", "audio", ringer.media)
                assertEquals("seed $seed", "video", ringer.crossing?.media)
            }
        }
        assertTrue("only $connected connected", connected > 150_000)
    }
}
