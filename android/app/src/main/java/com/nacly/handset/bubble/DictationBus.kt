package com.nacly.handset.bubble

/**
 * One state for the whole app: the service writes it, the bubble view and the
 * Quick Settings tile read it. A plain volatile field plus a callback instead of
 * a Flow because every writer already runs on the main thread.
 */
object DictationBus {
    @Volatile private var current: BubbleState = BubbleState.Idle

    val state: BubbleState get() = current

    /** The bubble, the keyboard panel and the tile each watch this. */
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<(BubbleState) -> Unit>()

    fun observe(listener: (BubbleState) -> Unit) {
        listeners.add(listener)
    }

    fun forget(listener: (BubbleState) -> Unit) {
        listeners.remove(listener)
    }

    fun set(next: BubbleState) {
        current = next
        listeners.forEach { it(next) }
    }
}
