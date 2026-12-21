package com.nacly.handset.bubble

/** What the bubble and the tile are showing. */
enum class BubbleState { Idle, Recording, Busy }

sealed class BubbleEvent {
    object Tap : BubbleEvent()
    object Stop : BubbleEvent()
    data class Done(val ok: Boolean) : BubbleEvent()
    object Cancel : BubbleEvent()
}

/**
 * The only place a state change is decided, so the bubble, the tile and the
 * service cannot disagree about what a tap means. Pure: no Android types.
 */
object BubbleMachine {
    fun reduce(state: BubbleState, event: BubbleEvent): BubbleState = when (event) {
        BubbleEvent.Tap -> when (state) {
            BubbleState.Idle -> BubbleState.Recording
            BubbleState.Recording -> BubbleState.Busy
            BubbleState.Busy -> BubbleState.Busy
        }
        BubbleEvent.Stop -> if (state == BubbleState.Recording) BubbleState.Busy else state
        is BubbleEvent.Done -> BubbleState.Idle
        BubbleEvent.Cancel -> BubbleState.Idle
    }
}
