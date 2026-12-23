package com.jum3a.livetranslate.session

import com.jum3a.livetranslate.ai.GroqException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicLong

/**
 * Output: the lines on screen and the status around them, in one place. Listening adds lines and
 * fills in what was said, translating fills in the translations; the screen, the saved transcript
 * and the reports read it. Every change is one atomic update, so the parts never overwrite each other.
 */
internal class Board(initial: EngineState) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<EngineState> = _state.asStateFlow()
    val value: EngineState get() = _state.value

    /** Line numbers, in the order the speech was heard. */
    val ids = AtomicLong(0)

    fun set(transform: (EngineState) -> EngineState) = _state.update(transform)

    fun find(id: Long): Entry? = _state.value.entries.firstOrNull { it.id == id }

    fun update(id: Long, transform: (Entry) -> Entry) = _state.update { st ->
        st.copy(entries = st.entries.map { if (it.id == id) transform(it) else it })
    }

    fun remove(id: Long) = _state.update { st -> st.copy(entries = st.entries.filterNot { it.id == id }) }
}

/** A short message for the screen about a failed request. */
internal fun friendly(e: Throwable): String = when {
    e is GroqException && e.isAuth -> "Groq key rejected"
    e is GroqException && e.isRateLimit -> "Groq limit reached"
    e is GroqException -> "Groq: ${e.message}"
    e is UnknownHostException -> "No internet"
    e is SocketTimeoutException -> "Timed out"
    e is IOException && e.message.isNullOrBlank() -> "Connection problem"
    else -> e.message ?: e.javaClass.simpleName
}
