package com.envi.wispr.dictionary

import org.junit.Assert.assertEquals
import org.junit.Test

class MicroThreadChoiceTest {
    @Test fun triesTheRuleFirstThenTheOtherThenKeepsTheFaster() {
        var state = MicroThreadChoice.State()
        assertEquals(1, MicroThreadChoice.choose(state, firstGuess = 1))
        state = MicroThreadChoice.record(state, 1, 925.0)
        assertEquals(4, MicroThreadChoice.choose(state, firstGuess = 1))
        state = MicroThreadChoice.record(state, 4, 307.0)
        assertEquals("Galaxy S25: 4 threads prime faster", 4, MicroThreadChoice.choose(state, firstGuess = 1))
    }

    @Test fun keepsOneThreadWhereItPrimesFaster() {
        val state = MicroThreadChoice.record(MicroThreadChoice.record(MicroThreadChoice.State(), 1, 778.0), 4, 986.0)
        assertEquals("Galaxy S26: 1 thread primes faster", 1, MicroThreadChoice.choose(state, firstGuess = 1))
    }

    @Test fun reMeasuresTheOtherSettingEverySixteenthTake() {
        var state = MicroThreadChoice.record(MicroThreadChoice.record(MicroThreadChoice.State(), 1, 900.0), 4, 300.0)
        val picks = (0 until 32).map { MicroThreadChoice.choose(state, 1).also { state = MicroThreadChoice.record(state, it, if (it == 4) 300.0 else 900.0) } }
        assertEquals(2, picks.count { it == 1 })
    }

    @Test fun survivesEncodingAndIgnoresGarbage() {
        val state = MicroThreadChoice.record(MicroThreadChoice.record(MicroThreadChoice.State(), 1, 778.0), 4, 986.0)
        assertEquals(state, MicroThreadChoice.decode(MicroThreadChoice.encode(state)))
        assertEquals(MicroThreadChoice.State(), MicroThreadChoice.decode("not a state"))
    }
}
