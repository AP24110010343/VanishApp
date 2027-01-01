package com.example.vanish

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.exp

class GuardWatchTest {
    /** Someone's timing: a usual value, how much it varies per action, and how much from one message to the next. */
    private class Person(val gap: Double, val held: Double, seed: Long, val mood: Double = 0.12) {
        private val random = Random(seed)
        private fun around(value: Double, shift: Double) = (value * exp(shift + random.nextGaussian() * 0.35)).toLong()

        /** Types one group of letters. Returns whether it raised an alarm. */
        fun type(watch: GuardWatch): Boolean {
            val a = random.nextGaussian() * mood
            val b = random.nextGaussian() * mood
            return (1..GuardWatch.LETTERS).count { watch.letter(around(gap, a), around(held, b)) } > 0
        }

        fun swipe(watch: GuardWatch) =
            (1..GuardWatch.SWIPES).count { watch.swipe(around(gap, 0.0), 200f) } > 0
    }

    private fun trained(person: Person) = GuardWatch().also { w -> repeat(40) { person.type(w) } }

    @Test
    fun `it stays quiet while it learns`() {
        val watch = GuardWatch()
        val someone = Person(180.0, 90.0, 1)
        assertFalse((1..Rhythm.LEARN_GROUPS).any { someone.type(watch) })
    }

    @Test
    fun `the owner is almost never bothered`() {
        for ((mood, most) in listOf(0.12 to 20, 0.2 to 60)) { // a steady typist and an uneven one
            var alarms = 0
            for (seed in 1L..20L) {
                val owner = Person(180.0, 90.0, seed, mood)
                val watch = trained(owner)
                repeat(200) { if (owner.type(watch)) { alarms++; watch.verified(afterAlarm = true) } }
            }
            println("owner alarms in 4000 messages at $mood: $alarms")
            assertTrue("$alarms alarms at $mood", alarms <= most)
        }
    }

    @Test
    fun `someone who types differently is noticed within a few messages`() {
        val others = listOf(320.0 to 120.0, 110.0 to 60.0, 260.0 to 140.0)
        for ((gap, held) in others) {
            val noticed = (1L..50L).count { seed ->
                val watch = trained(Person(180.0, 90.0, seed))
                val other = Person(gap, held, seed + 1_000)
                (1..6).any { other.type(watch) }
            }
            println("noticed $gap/$held: $noticed of 50")
            assertTrue("$gap/$held noticed $noticed of 50", noticed >= 45)
        }
    }

    @Test
    fun `it can't be taught by someone else`() {
        val watch = trained(Person(180.0, 90.0, 3))
        val other = Person(320.0, 130.0, 4)
        val alarms = (1..40).count { other.type(watch) }
        assertTrue("$alarms", alarms >= 30)
    }

    @Test
    fun `after an alarm the owner has some peace`() {
        val owner = Person(180.0, 90.0, 5)
        val watch = trained(owner)
        val oneHanded = Person(330.0, 130.0, 6)
        assertTrue((1..6).any { oneHanded.type(watch) })
        watch.verified(afterAlarm = true)
        assertFalse((1..3).any { oneHanded.type(watch) })
    }

    @Test
    fun `swipes are judged too`() {
        val owner = Person(120.0, 0.0, 7)
        val watch = GuardWatch()
        repeat(40) { owner.swipe(watch) }
        val other = Person(330.0, 0.0, 8)
        assertTrue((1..4).any { other.swipe(watch) })
    }

    @Test
    fun `rushing back through old messages is suspicious once`() {
        val watch = GuardWatch()
        watch.verified(afterAlarm = false)
        assertFalse((0..10).any { watch.scrolledBack(1f, 100_000L + it * 20_000L) }) // slow reading
        assertTrue((0..10).any { watch.scrolledBack(1f, 900_000L + it * 500L) })
        watch.verified(afterAlarm = true)
        assertFalse((0..30).any { watch.scrolledBack(1f, 910_000L + it * 100L) })
        watch.verified(afterAlarm = false) // opened again
        assertTrue((0..10).any { watch.scrolledBack(1f, 990_000L + it * 100L) })
    }

    @Test
    fun `pauses and strange values are ignored`() {
        val watch = GuardWatch()
        repeat(1_000) {
            assertFalse(watch.letter(0, 0))
            assertFalse(watch.letter(60_000, 90))
            assertFalse(watch.letter(-5, -5))
            assertFalse(watch.swipe(0, 0f))
        }
        assertFalse(watch.isChanged)
    }

    @Test
    fun `habits survive saving, damaged ones are ignored`() {
        val watch = trained(Person(180.0, 90.0, 9))
        val saved = watch.save()
        assertFalse(watch.isChanged)
        val again = GuardWatch().apply { load(saved) }
        assertEquals(saved, again.save())
        val other = Person(330.0, 130.0, 10)
        assertTrue((1..6).any { other.type(again) })
        val fresh = GuardWatch().save()
        for (bad in listOf("", ";", "1,2;3", "NaN,1,1,1,1;x", "-1,1,1,1,1;5,0,-1,0,0")) {
            assertEquals(fresh, GuardWatch().apply { load(bad) }.save())
        }
    }
}
