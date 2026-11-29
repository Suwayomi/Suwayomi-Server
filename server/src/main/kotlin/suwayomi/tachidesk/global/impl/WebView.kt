package suwayomi.tachidesk.global.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.websocket.WsContext
import io.javalin.websocket.WsMessageContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.cef.CefClient
import suwayomi.tachidesk.manga.impl.update.Websocket
import xyz.nulldev.androidcompat.webkit.CefHelper
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

object WebView : Websocket<String>() {
    private val logger = KotlinLogging.logger {}
    private val sessions = mutableListOf<Session>()
    private val ctxToSession = ConcurrentHashMap<WsContext, Session>()

    override fun addClient(ctx: WsContext) {
        val client = runBlocking { CefHelper.createClient() }
        val view = KcefWebView(client, ctx)
        val session = Session(client, ConcurrentHashMap(mutableMapOf(ctx to view)))
        synchronized(sessions) {
            sessions.add(session)
        }
        ctxToSession.put(ctx, session)
        logger.debug { "Created session $session" }
        super.addClient(ctx)
        ctx.enableAutomaticPings()
    }

    override fun removeClient(ctx: WsContext) {
        super.removeClient(ctx)
        val session = ctxToSession.remove(ctx) ?: throw IllegalStateException("no session associated with context")
        val view = session.instances.remove(ctx) ?: throw IllegalStateException("no view in session associated with context")
        view.destroy()
        if (session.instances.isEmpty()) {
            logger.debug { "Removing session $session" }
            synchronized(sessions) {
                if (sessions.remove(session)) { // this may return false if multiple sessions are closed concurrently, which is fine
                    logger.debug { "Destroying KCEF client ${session.kcefClient}" }
                    session.kcefClient.dispose()
                }
            }
        }
    }

    // Frames are sent from a background thread and events from KCEF's threads. Sends are asynchronous,
    // the lock only keeps them from being queued concurrently.
    override fun notifyClient(
        ctx: WsContext,
        value: String?,
    ) {
        if (value != null) {
            synchronized(ctx) { ctx.send(value) }
        }
    }

    fun sendFrame(
        ctx: WsContext,
        jpeg: ByteArray,
        source: KcefWebView,
    ) {
        // a frame encoded while its WebView was being destroyed must not reach the next client
        source.unacknowledgedFrames.incrementAndGet()
        try {
            synchronized(ctx) { ctx.send(ByteBuffer.wrap(jpeg)) }
        } catch (e: Exception) {
            source.unacknowledgedFrames.decrementAndGet()
            throw e
        }
    }

    private data class Session(
        val kcefClient: CefClient,
        val instances: ConcurrentHashMap<WsContext, KcefWebView>,
    )

    @Serializable
    sealed class TypeObject

    @Serializable
    @SerialName("loadUrl")
    private data class LoadUrlMessage(
        val url: String,
        val width: Int,
        val height: Int,
    ) : TypeObject()

    @Serializable
    @SerialName("resize")
    private data class ResizeMessage(
        val width: Int,
        val height: Int,
    ) : TypeObject()

    @Serializable
    @SerialName("event")
    data class JsEventMessage(
        val eventType: String,
        val clickX: Float,
        val clickY: Float,
        val button: Int? = null,
        val ctrlKey: Boolean? = null,
        val shiftKey: Boolean? = null,
        val altKey: Boolean? = null,
        val metaKey: Boolean? = null,
        val key: String? = null,
        val code: String? = null,
        val clientX: Float? = null,
        val clientY: Float? = null,
        val deltaY: Float? = null,
    ) : TypeObject()

    @Serializable
    @SerialName("paste")
    data class JsPasteMessage(
        val data: String,
    ) : TypeObject()

    @Serializable
    @SerialName("copy")
    class JsCopyMessage : TypeObject()

    @Serializable
    @SerialName("ping")
    class JsPingMessage : TypeObject()

    @Serializable
    @SerialName("frameReceived")
    class JsFrameReceivedMessage : TypeObject()

    override fun handleRequest(ctx: WsMessageContext) {
        val session = ctxToSession.get(ctx) ?: return
        val dr = session.instances.get(ctx) ?: return
        try {
            val event = Json.decodeFromString<TypeObject>(ctx.message())
            when (event) {
                is LoadUrlMessage -> {
                    val url = event.url
                    dr.loadUrl(url)
                    dr.resize(event.width, event.height)
                    logger.debug { "Loading URL $url" }
                }

                is ResizeMessage -> {
                    dr.resize(event.width, event.height)
                }

                is JsEventMessage -> {
                    dr.event(event)
                }

                is JsPasteMessage -> {
                    dr.paste(event.data)
                }

                is JsCopyMessage -> {
                    dr.copy()
                }

                is JsPingMessage -> {
                    notifyClient(ctx, "{\"type\":\"pong\"}")
                }

                is JsFrameReceivedMessage -> {
                    dr.unacknowledgedFrames.updateAndGet { maxOf(0, it - 1) }
                }
            }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to deserialize client request: ${ctx.message()}" }
        }
    }
}
