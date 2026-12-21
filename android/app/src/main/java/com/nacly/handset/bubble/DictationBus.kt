package com.nacly.handset.bubble

/**
 * One state for the whole app: the service writes it, the bubble view and the
 * Quick Settings tile read it. A plain volatile field plus a callback instead of
 * a Flow because every writer already runs on the main thread.
 */
object DictationBus {
    @Volatile private var current: BubbleState = BubbleState.Idle

    val state: BubbleState get() = current

    /** Set by the accessibility service while the bubble window exists. */
    @Volatile var listener: ((BubbleState) -> Unit)? = null

    fun set(next: BubbleState) {
        current = next
        listener?.invoke(next)
    }
}
