package dev.dineos.app.data

import dev.dineos.api.model.OrderOut
import dev.dineos.app.di.ApiJson
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException

/** What the order stream says, in the order it says it. */
sealed interface StreamEvent {
    /** The server accepted the connection. */
    data object Open : StreamEvent

    /** An order was placed or changed. [id] is the SSE event id: sending it back as
     * Last-Event-ID on the next connection asks the server for what was missed. */
    data class Order(val id: String?, val order: OrderOut) : StreamEvent
}

/** The server will never serve this stream to this person (403: not a manager; 404: an API that
 * doesn't have it yet). Retrying can't help, so the feed stops asking and stays on pull-to-refresh. */
class StreamRefused(val code: Int) : IOException("HTTP $code")

/** One connection to `GET /v1/orders/stream`. The flow emits [StreamEvent.Open], then orders; it
 * completes when the server closes the stream (it does at the end of the access token's life)
 * and fails with an [IOException] when the connection breaks. Collecting it opens the
 * connection; cancelling the collector closes it. */
interface OrderStream {
    fun connect(lastEventId: String?): Flow<StreamEvent>
}

@Serializable
private data class OrderEvent(val order: OrderOut)

/** [client] must carry the bearer token and token refresher, and have a read timeout longer than
 * the server's 15 s heartbeat: a connection that goes quiet for that long is dead, and the
 * timeout is how this finds out. */
class SseOrderStream(private val client: OkHttpClient, private val baseUrl: HttpUrl) : OrderStream {
    override fun connect(lastEventId: String?): Flow<StreamEvent> = callbackFlow {
        val request = Request.Builder()
            .url(baseUrl.resolve("v1/orders/stream")!!)
            .header("Accept", "text/event-stream")
            .apply { if (lastEventId != null) header("Last-Event-ID", lastEventId) }
            .build()
        val source = EventSources.createFactory(client).newEventSource(
            request,
            object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    trySend(StreamEvent.Open)
                }

                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    if (type != "order") return
                    // An event this build can't read (a newer API) is skipped, not fatal: the
                    // next pull brings the order in whatever shape this build understands.
                    val order = try {
                        ApiJson.decodeFromString<OrderEvent>(data).order
                    } catch (_: SerializationException) {
                        return
                    }
                    trySend(StreamEvent.Order(id, order))
                }

                override fun onClosed(eventSource: EventSource) {
                    close()
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    val code = response?.code
                    close(
                        when {
                            code == 403 || code == 404 -> StreamRefused(code)
                            t is IOException -> t
                            else -> IOException(t?.message ?: "stream failed${code?.let { " (HTTP $it)" }.orEmpty()}")
                        },
                    )
                }
            },
        )
        awaitClose { source.cancel() }
        // Unlimited: the collector can be busy re-pulling the day while events arrive, and none may be lost.
    }.buffer(Channel.UNLIMITED)
}
