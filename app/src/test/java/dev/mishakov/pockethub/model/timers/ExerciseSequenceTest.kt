package dev.mishakov.pockethub.model.timers

import org.junit.Assert.assertEquals
import org.junit.Test

class ExerciseSequenceTest {
    @Test
    fun fillsOnlyBlankPositionsUsingTheOriginalSequence() {
        val examples = listOf(
            "А,,,," to "А,А,А,А,А",
            "А,Б,," to "А,Б,А,Б",
            "А,Б,В,,," to "А,Б,В,А,Б,В",
            ",А,Б,В,,,," to "А,А,Б,В,Б,В,А,Б",
            "А,,Б,,," to "А,А,Б,Б,А,Б",
            "  , А ,\t,Б,,В,," to " А , А ,Б,Б,В,В, А ,Б",
            "А,Б" to "А,Б",
            ",  ," to ",  ,"
        )
        for ((input, expected) in examples) {
            assertEquals(input, expected.split(','), input.split(',').repeatExerciseSequence())
        }
    }
}
