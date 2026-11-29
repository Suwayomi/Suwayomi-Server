package suwayomi.tachidesk.global.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.websocket.WsContext
import io.javalin.websocket.WsMessageContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.cef.CefClient
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import suwayomi.tachidesk.manga.impl.update.Websocket
import xyz.nulldev.androidcompat.webkit.CefHelper
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

object WebView : Websocket<String>() {
    private val logger = KotlinLogging.logger {}
    private val sessions = mutableListOf<Session>()
    private val ctxToSession = ConcurrentHashMap<WsContext, Session>()
    private val idToSession = ConcurrentHashMap<Uuid, Session>()

    override fun addClient(ctx: WsContext) {
        val givenSessionId = ctx.queryParam("sessionId")
        if (givenSessionId == null) {
            val client = runBlocking { CefHelper.createClient() }
            val sessionId = Uuid.random()
            val view = KcefWebView(client, ctx, sessionId)
            val session = Session(sessionId, client, ConcurrentHashMap(mutableMapOf(ctx to view)))
            synchronized(sessions) {
                sessions.add(session)
            }
            idToSession.put(sessionId, session)
            ctxToSession.put(ctx, session)
            client.apply {
                addLifeSpanHandler(LifeSpanHandler(session))
                addDisplayHandler(DisplayHandler(session))
                addLoadHandler(LoadHandler(session))
            }
            logger.debug { "Created session $session" }
        } else {
            val sessionId = Uuid.parse(givenSessionId)
            // synchronize with global state to prevent another tab from killing this session while we add a client to it
            val session =
                synchronized(sessions) {
                    val session = idToSession.get(sessionId) ?: throw IllegalArgumentException("Invalid session id")
                    val view = KcefWebView(session.kcefClient, ctx, sessionId)
                    session.instances.put(ctx, view)
                    session
                }
            ctxToSession.put(ctx, session)
            logger.debug { "Attached client to session $session" }
        }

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
                // check isEmpty again to ensure we do not remove a session that concurrently gained a new instance
                // this may return false if multiple sessions are closed concurrently, which is fine
                if (session.instances.isEmpty() && sessions.remove(session)) {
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
        val id: Uuid,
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
                    notifyClient(ctx, """{"type":"pong","sessionId":"${session.id}"}""")
                }

                is JsFrameReceivedMessage -> {
                    dr.unacknowledgedFrames.updateAndGet { maxOf(0, it - 1) }
                }
            }
        } catch (e: Exception) {
            logger.warn(e) { "Failed to deserialize client request: ${ctx.message()}" }
        }
    }

    // / Cef session handler methods

    private fun ConcurrentHashMap<WsContext, KcefWebView>.findCtx(browser: CefBrowser): KcefWebView? =
        this.values.find {
            it.browser ==
                browser
        }

    private class LifeSpanHandler(
        private val session: Session,
    ) : CefLifeSpanHandlerAdapter() {
        override fun onAfterCreated(browser: CefBrowser) {
            val ua = System.getProperty("http.agent")
            logger.debug { "Setting user agent $ua" }
            val args = """
            {
                "userAgent": ${Json.encodeToString(ua)}
            }
            """
            browser.devToolsClient.executeDevToolsMethod("Emulation.setUserAgentOverride", args).whenComplete { res, ex ->
                if (ex != null) {
                    logger.error(ex) { "Failed to set user agent" }
                } else {
                    logger.debug { "Successfully set user agent: $res" }
                }
                session.instances.findCtx(browser)?.lateLoadDone()
            }
        }

        override fun onBeforePopup(
            browser: CefBrowser,
            frame: CefFrame,
            target_url: String,
            target_frame_name: String,
        ): Boolean {
            session.instances.findCtx(browser)?.handlePopup(target_url, target_frame_name)
            return true
        }
    }

    private class DisplayHandler(
        private val session: Session,
    ) : CefDisplayHandlerAdapter() {
        override fun onConsoleMessage(
            browser: CefBrowser,
            level: CefSettings.LogSeverity,
            message: String,
            source: String,
            line: Int,
        ): Boolean {
            session.instances.findCtx(browser)?.handleConsoleMessage(level, message, source, line)
            return true
        }

        override fun onAddressChange(
            browser: CefBrowser,
            frame: CefFrame,
            url: String,
        ) {
            session.instances.findCtx(browser)?.handleAddressChange(frame, url)
        }

        override fun onStatusMessage(
            browser: CefBrowser,
            value: String,
        ) {
            session.instances.findCtx(browser)?.handleStatusChange(value)
        }
    }

    private class LoadHandler(
        private val session: Session,
    ) : CefLoadHandlerAdapter() {
        override fun onLoadEnd(
            browser: CefBrowser,
            frame: CefFrame,
            httpStatusCode: Int,
        ) {
            session.instances.findCtx(browser)?.handleLoadEnd(frame, httpStatusCode)
        }

        override fun onLoadError(
            browser: CefBrowser,
            frame: CefFrame,
            errorCode: CefLoadHandler.ErrorCode,
            errorText: String,
            failedUrl: String,
        ) {
            session.instances.findCtx(browser)?.handleLoadError(frame, errorCode, errorText, failedUrl)
        }
    }
}
