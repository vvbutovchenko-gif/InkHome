package app.inkhome.integration.alreader

import app.inkhome.contracts.ReaderProbe
import app.inkhome.contracts.ReaderSnapshot
import app.inkhome.contracts.ReadingState

/** A launched intent and a dated backup cannot establish a live reading session. */
class AlReaderProbe(private val clock: () -> Long = System::currentTimeMillis) : ReaderProbe {
    override suspend fun snapshot(): ReaderSnapshot = unavailable()

    internal fun unavailable() = ReaderSnapshot(
        state = ReadingState.UNKNOWN,
        bookId = null,
        source = "AlReaderX 1.37 / нет подтверждённого источника",
        observedAtMillis = clock()
    )
}
