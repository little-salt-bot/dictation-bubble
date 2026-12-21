package com.nacly.handset.bubble

import org.junit.Assert.assertEquals
import org.junit.Test

/** The bubble, the tile and the service all read this table, so it is tested on its own. */
class BubbleStateTest {

    @Test
    fun tapStartsFromIdle() {
        assertEquals(BubbleState.Recording, BubbleMachine.reduce(BubbleState.Idle, BubbleEvent.Tap))
    }

    @Test
    fun tapStopsFromRecording() {
        assertEquals(BubbleState.Busy, BubbleMachine.reduce(BubbleState.Recording, BubbleEvent.Tap))
    }

    @Test
    fun tapIsIgnoredWhileBusy() {
        assertEquals(BubbleState.Busy, BubbleMachine.reduce(BubbleState.Busy, BubbleEvent.Tap))
    }

    @Test
    fun stopOnlyLeavesRecording() {
        assertEquals(BubbleState.Busy, BubbleMachine.reduce(BubbleState.Recording, BubbleEvent.Stop))
        assertEquals(BubbleState.Idle, BubbleMachine.reduce(BubbleState.Idle, BubbleEvent.Stop))
    }

    @Test
    fun doneAndCancelReturnToIdle() {
        assertEquals(BubbleState.Idle, BubbleMachine.reduce(BubbleState.Busy, BubbleEvent.Done(true)))
        assertEquals(BubbleState.Idle, BubbleMachine.reduce(BubbleState.Recording, BubbleEvent.Cancel))
    }
}
