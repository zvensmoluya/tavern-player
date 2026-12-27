package io.github.zvensmoluya.tavernplayer.conversation.web

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.*
import androidx.compose.material3.ColorScheme
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.readingCss
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The shell manages script lifetimes by id and hash. Only frame.create needs the source text. */
internal class BrowserProgramView(val original: JsonElement) {
    val sources = (original as? JsonObject)?.get("sources")?.jsonArray.orEmpty()
    val metadata = if (sources.isEmpty()) original else JsonObject(
        original.jsonObject + ("sources" to JsonArray(sources.map { JsonObject(it.jsonObject - "content") }))
    )
}

internal fun JsonObjectBuilder.putSnapshotChanges(previous: JsonObject, next: JsonObject) {
    val changes = linkedMapOf<String, JsonElement>()
    for ((key, value) in next) {
        if (key == "messages" || value == previous[key]) continue
        // Only an active-only commit reuses the immutable items. Any content edit or missing
        // baseline sends the full library, even if several commits were coalesced.
        if (key == "presetLibrary" && value is JsonObject && value["items"] is JsonObject &&
            value["items"] === (previous[key] as? JsonObject)?.get("items")
        ) {
            put("presetSelection", JsonObject(value - "items"))
        } else changes[key] = value
    }
    put("changes", JsonObject(changes))
}

/** One visible WebView, with a trusted shell and a different origin for author programs. */
class BrowserSession(
    private val webView: WebView,
    private val environment: BrowserEnvironment,
    initial: ChatUiState,
    private val invoke: suspend (BrowserActor, String, String, JsonObject) -> JsonObject,
    private val uiAction: (String, String?) -> Unit,
    private val onFailure: (String) -> Unit,
    private val startAtOpening: Boolean = false,
    private var colors: ColorScheme = ReadingAppearance().scheme(
        webView.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES),
) {
    val epoch: String = UUID.randomUUID().toString()
    private val conversationId = requireNotNull(initial.conversationId)
    // A reply may finish between mounting the WebView and its first ready packet.
    private val initialSettledMessage = initial.messages.lastOrNull()
        ?.takeUnless { it.status == ChatMessageStatus.STREAMING }?.message?.id
    private val character = initial.character
    private val authorOrigin = "https://c-${BrowserProgramReader.sha256(conversationId).take(24)}.cards.invalid"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val frames = ConcurrentHashMap<String, Frame>()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var state = initial
    private var ready = false
    private var released = false
    private var failed = false
    private var updateJob: Job? = null
    private var lastSend = 0L
    @Volatile private var readingStyle = colors.readingCss().toByteArray()
    private var styleVersion = 0
    private var avatars = JsonObject(emptyMap())
    private var links = BranchLinks()
    private data class OpeningCover(val file: File, val path: String = "/opening-cover/${UUID.randomUUID()}")
    @Volatile private var openingCover: OpeningCover? = null
    private var sentAvatars: JsonObject? = null
    private var sentTurnGuidance: JsonObject? = null
    private var sentSnapshot: JsonObject? = null
    private var characterProgram = initial.browserSnapshot["program"]?.let(::BrowserProgramView)
    private var preparingProgram: JsonElement? = null
    private var preparedPresetId: JsonElement? = null
    private var loadedPresetId: JsonElement? = null
    private var preparedPreset = BrowserProgramView(JsonNull)
    private var prepareJob: Job? = null
    private val handled = LinkedHashMap<String, JsonObject>()
    private val inFlight = mutableSetOf<String>()
    private val frameOperations = mutableMapOf<String, MutableSet<Job>>()
    private data class Frame(val actor: BrowserActor, val html: String, val kind: String, val snapshot: JsonObject?,
                             val viewportHeight: Int, val presetId: JsonElement?, val sourceHash: JsonElement?)

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
            error("系统 WebView 版本过旧，请更新 Android System WebView")
        with(webView.settings) {
            javaScriptEnabled = true
            // 作者页面用 localStorage 保存主题、字号等页面本地偏好；每个会话的独立来源让这些存储互不可见。
            domStorageEnabled = true
            allowFileAccess = false; allowContentAccess = false
            @Suppress("DEPRECATION")
            setAllowFileAccessFromFileURLs(false)
            @Suppress("DEPRECATION")
            setAllowUniversalAccessFromFileURLs(false)
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            // Existing character images may be HTTP. CSP forbids HTTP scripts/styles/connects,
            // and the interceptor only routes image requests to the existing image validator.
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                if (isResizeObserverNotification(consoleMessage.message())) {
                    android.util.Log.w("PlayerWeb", consoleMessage.message())
                    return true
                }
                // Author programs also use console.error for recoverable states (e.g. waiting for initial data).
                // Script exceptions are reported by the frame error/rejection listeners as well.
                if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                    (consoleMessage.sourceId().orEmpty().startsWith("$ROOT_ORIGIN/") || consoleMessage.message().startsWith("Uncaught ")))
                    onFailure("网页程序报告错误：${consoleMessage.message().take(240)}")
                return true
            }
            override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
        }
        WebViewCompat.addWebMessageListener(webView, "PlayerBridge", setOf(ROOT_ORIGIN)) { _, message, origin, mainFrame, _ ->
            if (!mainFrame || origin.toString() != ROOT_ORIGIN || released) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            if (raw.length > 3 * 1024 * 1024) { onFailure("网页请求超过限制"); return@addWebMessageListener }
            scope.launch { handle(raw) }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                return try { response(request) }
                catch (error: Exception) {
                    if (request.method == "GET" && !request.isForMainFrame && isImageRequest(request)) {
                        return result("image/svg+xml", MISSING_IMAGE)
                    }
                    scope.launch { onFailure("网页资源不可用：${error.message?.take(180) ?: "读取失败"}") }
                    result("text/plain", "Resource unavailable".toByteArray(), status = 403)
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val value = request.url.toString()
                return !(value == "$ROOT_ORIGIN/web/index.html" || (!request.isForMainFrame && value.startsWith("$authorOrigin/frame/")))
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                release(); onFailure("网页渲染进程已退出，请重新打开对话；已保存的消息保留")
                return true
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onFailure("网页消息区加载失败，请重新打开对话")
            }
        }
        webView.loadUrl("$ROOT_ORIGIN/web/index.html")
        preparePreset()
    }

    fun update(next: ChatUiState, chatAvatars: JsonObject = avatars, branchLinks: BranchLinks = links,
               coverPath: String? = openingCover?.file?.path, nextColors: ColorScheme = colors) {
        if (released || next.conversationId != conversationId) return
        if (nextColors !== colors) {
            colors = nextColors
            readingStyle = colors.readingCss().toByteArray()
            styleVersion++
            if (ready) sendReadingStyle()
        }
        val program = next.browserSnapshot["program"]
        if (characterProgram?.original !== program) characterProgram = program?.let(::BrowserProgramView)
        state = next
        avatars = chatAvatars
        links = branchLinks
        if (coverPath != openingCover?.file?.path) openingCover = coverPath?.let { OpeningCover(File(it)) }
        if (!next.running && !next.browserGenerating) preparePreset()
        updateJob?.cancel()
        val elapsed = android.os.SystemClock.uptimeMillis() - lastSend
        val wait = if (next.running && elapsed < 50) 50 - elapsed else 0
        updateJob = scope.launch { if (wait > 0) delay(wait); sendSnapshot() }
    }

    private fun preparePreset() {
        val raw = state.browserSnapshot["presetProgram"] ?: return
        val presetId = state.browserSnapshot["presetId"]
        if (raw == preparingProgram && presetId == preparedPresetId) return
        preparingProgram = raw
        preparedPresetId = presetId
        prepareJob?.cancel()
        prepareJob = scope.launch {
            val program = json.decodeFromJsonElement<io.github.zvensmoluya.tavernplayer.content.BrowserProgram>(raw)
            val prepared = try { environment.prepare(program) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { program.copy(blockedSourceIds = program.sources.map { it.id }.toSet(), diagnostics = program.diagnostics + "当前预设的程序无法完成装载校验") }
            val checked = if (prepared.mvu != null) prepared.copy(mvu = null,
                diagnostics = prepared.diagnostics + "预设内的 MVU 注册不能替换当前会话的角色 Schema，已停用该注册") else prepared
            if (preparingProgram === raw) {
                loadedPresetId = presetId
                preparedPreset = BrowserProgramView(json.encodeToJsonElement(checked))
                sendSnapshot()
            }
        }
    }

    private fun snapshot(): JsonObject = buildJsonObject {
        state.browserSnapshot.forEach { (key, value) ->
            if (key != "program" && key != "presetProgram") put(key, value)
        }
        characterProgram?.let { put("program", it.metadata) }
        put("presetProgram", preparedPreset.metadata)
        put("preparedPresetId", loadedPresetId ?: JsonNull)
        put("generation", state.browserGeneration)
        put("generating", state.running || state.browserGenerating)
        val ui = state.messages.associateBy { it.message.id }
        putJsonArray("messages") {
            state.browserSnapshot["messages"]?.jsonArray?.forEach { raw ->
                val message = raw.jsonObject
                val display = ui[message["id"]?.jsonPrimitive?.content]
                add(buildJsonObject {
                    message.forEach { (key, value) -> put(key, value) }
                    put("display", display?.displayContent ?: message["message"]?.jsonPrimitive?.content.orEmpty())
                    display?.replyNotice?.let { put("replyNotice", it) }
                    putJsonArray("reasoning") { display?.displayReasoning?.forEach { add(it) } }
                })
            }
        }
    }
    private fun sendSnapshot() {
        if (!ready || released) return
        lastSend = android.os.SystemClock.uptimeMillis()
        val next = snapshot()
        val previous = sentSnapshot
        sentSnapshot = next
        send(buildJsonObject {
            put("type", if (previous == null) "snapshot" else "delta"); put("epoch", epoch)
            if (previous == null) put("snapshot", next) else {
                putSnapshotChanges(previous, next)
                val before = previous["messages"]!!.jsonArray.associateBy { it.jsonObject["turnId"] }
                val messages = next["messages"]!!.jsonArray
                put("messages", JsonArray(messages.filter { before[it.jsonObject["turnId"]] != it }))
                val order = messages.map { it.jsonObject.getValue("turnId") }
                if (order != previous["messages"]!!.jsonArray.map { it.jsonObject.getValue("turnId") }) {
                    put("order", JsonArray(order))
                }
            }
            if (sentAvatars != avatars || previous == null) {
                put("avatars", avatars)
                sentAvatars = avatars
            }
            // snapshot() 也会发给作者程序。本轮提示只随可信消息外壳的展示数据传递。
            val guidance = buildJsonObject {
                for (item in state.messages) if (item.message.role == MessageRole.USER && item.turnGuidance.isNotBlank()) {
                    put(item.message.id, item.turnGuidance)
                }
            }
            if (sentTurnGuidance != guidance || previous == null) {
                put("turnGuidance", guidance)
                sentTurnGuidance = guidance
            }
            putJsonObject("flags") {
                put("busy", state.busy || state.anotherGenerating); put("running", state.running); put("browserGenerating", state.browserGenerating)
                // Keep the model name in the trusted shell, outside the author snapshot and deltas.
                state.streamingModelName?.let { put("streamingModelName", it) }
                put("canRequestTurn", state.canRequestTurn)
                put("anchor", links.anchor)
                val changedWhileLoading = previous == null && state.messages.lastOrNull()?.message?.id != initialSettledMessage
                put("replyEntry", links.replyEntry ?: if (changedWhileLoading) -1 else null)
                put("startAtOpening", startAtOpening)
                put("openingCover", openingCover?.path)
                links.current?.branch?.let { origin ->
                    put("originTurn", origin.localTurnId)
                    put("originBefore", origin.rewritten)
                    put("parentTitle", links.parentTitle)
                }
                putJsonObject("paths") {
                    links.children.groupingBy { requireNotNull(it.branch).parentTurnId }.eachCount().forEach { (id, count) -> put(id, count) }
                }
                put("retryAvailable", state.retryAvailable); put("regenerateAvailable", state.regenerateAvailable)
                put("rewriteAvailable", state.rewriteAvailable)
                put("variantNavigationAvailable", state.variantNavigationAvailable); put("notice", state.message)
            }
        })
    }
    private fun send(packet: JsonObject) {
        if (!released) webView.evaluateJavascript("window.Player && window.Player.receive(JSON.parse(${JsonPrimitive(packet.toString())}))", null)
    }

    private suspend fun handle(raw: String) {
        val request = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val id = request["id"]?.jsonPrimitive?.contentOrNull ?: return
        if (id.length > 128) return
        handled[id]?.let { send(it); return }
        if (!inFlight.add(id)) return
        val packet = try {
            val method = request["method"]?.jsonPrimitive?.content ?: error("缺少宿主操作")
            val args = request["args"] as? JsonObject ?: JsonObject(emptyMap())
            if (method != "ready") require(request["epoch"]?.jsonPrimitive?.content == epoch) { "网页运行实例已失效" }
            val value: JsonElement = when {
                method == "ready" -> {
                    ready = true; sentSnapshot = null; sendSnapshot()
                    if (styleVersion > 0) sendReadingStyle()
                    JsonNull
                }
                method == "frame.create" -> createFrame(args)
                method == "frame.dispose" -> {
                    val token = args["token"]?.jsonPrimitive?.content
                    frames.remove(token); frameOperations.remove(token)?.forEach { it.cancel() }; JsonNull
                }
                method.startsWith("ui.") -> {
                    require(request["actorToken"] == null) { "作者页面不能调用播放器 UI 接口" }
                    val action = method.removePrefix("ui.")
                    require(action in setOf("edit", "origin", "paths", "retry", "previous", "next", "regenerate", "rewrite")) { "未支持的界面操作" }
                    val sameEraTail = action in setOf("retry", "previous", "next", "regenerate", "rewrite") && state.eraScriptId != null && args["variant"] is JsonPrimitive &&
                        args["variant"] == state.browserSnapshot["messages"]?.jsonArray?.lastOrNull()?.jsonObject?.get("variantId")
                    require(sameEraTail || request["revision"] == state.browserSnapshot["revision"]) { "消息已更新，请重试" }
                    require(if (action in setOf("edit", "origin", "paths")) !state.busy else state.canRequestTurn) { "会话正在处理操作" }
                    val messageId = args["id"]?.jsonPrimitive?.contentOrNull
                    if (action == "rewrite") require(state.rewriteAvailable && messageId == state.messages.last().message.id) {
                        "原稿已变更，请重新选择"
                    }
                    uiAction(action, messageId)
                    buildJsonObject { put("accepted", true) }
                }
                method.startsWith("host.") -> {
                    check(!failed) { "当前网页运行实例已停止，请重新加载" }
                    val frame = frames[request["actorToken"]?.jsonPrimitive?.content] ?: error("作者页面已销毁")
                    require(frame.kind == "page" || frame.kind == "script") { "该网页实例没有业务操作权限" }
                    val actor = frame.actor
                    if (method == "host.floor.settings") {
                        require(frame.kind == "script" && actor.scriptId?.startsWith("preset:") == true &&
                            frame.presetId == args["presetId"] && frame.sourceHash == args["sha256"]) {
                            "预设面板已失效"
                        }
                    }
                    if (method == "host.preset.write" && actor.scriptId?.startsWith("preset:") == true) {
                        require(frame.presetId == args["activeId"]) { "脚本所属预设已切换" }
                    }
                    if (actor.turnId != null) require(state.browserSnapshot["messages"]?.jsonArray?.any {
                        it.jsonObject["turnId"]?.jsonPrimitive?.content == actor.turnId && it.jsonObject["variantId"]?.jsonPrimitive?.content == actor.variantId
                    } == true) { "页面所属候选已失效" }
                    val job = currentCoroutineContext().job
                    val operations = frameOperations.getOrPut(actor.id) { mutableSetOf() }
                    operations.add(job)
                    try { invoke(actor, request["revision"]?.jsonPrimitive?.content ?: error("缺少状态版本"), method.removePrefix("host."), args) }
                    finally { operations.remove(job) }
                }
                else -> error("未支持的网页请求")
            }
            buildJsonObject { put("type", "result"); put("id", id); put("result", value) }
        } catch (error: Exception) {
            if (error is BrowserPersistenceException) {
                failed = true
                send(buildJsonObject { put("type", "fatal"); put("message", error.message); put("epoch", epoch) })
                onFailure(error.message ?: "网页状态未保存，请重新加载")
            }
            buildJsonObject { put("type", "result"); put("id", id); put("error", if (error is CancellationException) "操作已取消，已保存变更保留" else error.message?.take(240) ?: "宿主操作失败") }
        }
        inFlight.remove(id); handled[id] = packet
        while (handled.size > 256) handled.remove(handled.keys.first())
        send(packet)
    }

    private fun createFrame(args: JsonObject): JsonObject {
        require(frames.size < 512) { "当前会话的网页实例达到 512 个上限" }
        val kind = args["kind"]?.jsonPrimitive?.content
        require(kind in setOf("static", "page", "script", "session")) { "无效网页类型" }
        if (kind == "session") require(frames.values.none { it.kind == "session" }) { "会话协调器已存在" }
        val sourceId = args["sourceId"]?.jsonPrimitive?.contentOrNull
        val source = if (kind == "script") (characterProgram?.sources.orEmpty() + preparedPreset.sources)
            .firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.content == sourceId && it.jsonObject["enabled"]?.jsonPrimitive?.boolean == true }?.jsonObject
            ?: error("脚本来源未启用") else null
        val message = if (kind == "page" || kind == "static") state.browserSnapshot["messages"]?.jsonArray?.firstOrNull {
            it.jsonObject["id"]?.jsonPrimitive?.content == args["messageId"]?.jsonPrimitive?.content
        }?.jsonObject ?: error("消息已失效") else null
        if (kind == "page") require(message?.get("status")?.jsonPrimitive?.content == "COMPLETE") { "消息尚未完成" }
        val token = UUID.randomUUID().toString()
        val actor = BrowserActor(token, message?.get("turnId")?.jsonPrimitive?.content, message?.get("variantId")?.jsonPrimitive?.content, sourceId)
        val html = source?.get("content")?.jsonPrimitive?.content ?: args["html"]?.jsonPrimitive?.content ?: error("缺少网页内容")
        require(html.length <= 2 * 1024 * 1024) { "网页超过 2 MiB" }
        frames[token] = Frame(actor, html, kind!!, if (kind == "session") snapshot() else null,
            args["viewportHeight"]?.jsonPrimitive?.intOrNull?.coerceIn(100, 5000) ?: 800, loadedPresetId, source?.get("sha256"))
        return buildJsonObject { put("token", token); put("url", "$authorOrigin/frame/$token") }
    }

    private fun response(request: WebResourceRequest): WebResourceResponse {
        require(!released) { "网页运行实例已结束" }
        require(request.method == "GET") { "网页资源仅允许 GET" }
        val uri = request.url; val origin = "${uri.scheme}://${uri.authority}"
        if (origin == ROOT_ORIGIN || origin == authorOrigin) {
            if (origin == ROOT_ORIGIN && uri.path?.startsWith("/opening-cover/") == true) {
                val cover = openingCover?.takeIf { it.path == uri.path }
                val stream = try { cover?.file?.inputStream() } catch (_: java.io.FileNotFoundException) { null }
                // Host-selected artwork is only for the player shell. The author's /avatar keeps its own source.
                return WebResourceResponse("image/png", null, 200, "OK",
                    mapOf("Cache-Control" to "no-store", "Cross-Origin-Resource-Policy" to "same-origin"),
                    stream ?: ByteArrayInputStream(byteArrayOf()))
            }
            if (uri.path == "/favicon.ico") return result("image/x-icon", ByteArray(0))
            if (uri.path?.startsWith("/web/") == true) {
                val name = uri.path!!.removePrefix("/web/")
                require(name in BrowserEnvironment.ASSETS && name != "parent.html")
                val mime = when { name.endsWith(".html") -> "text/html"; name.endsWith(".css") -> "text/css"; name.endsWith(".json") -> "application/json"; else -> "application/javascript" }
                val asset = environment.asset(name)
                val bytes = if (name == "palette.css") asset + readingStyle else asset
                return result(mime, bytes, csp = if (origin == ROOT_ORIGIN) shellCsp() else authorCsp())
            }
            if (origin == authorOrigin && uri.path?.startsWith("/frame/") == true) {
                val frame = frames[uri.lastPathSegment] ?: error("网页实例已失效")
                val configuration = buildJsonObject {
                    put("epoch", epoch); put("rootOrigin", ROOT_ORIGIN); put("html", frame.html); put("kind", frame.kind)
                    put("actor", json.encodeToJsonElement(frame.actor))
                    frame.snapshot?.let { put("snapshot", it) }
                    put("viewportHeight", frame.viewportHeight)
                }.toString().replace("<", "\\u003c")
                val body = environment.asset("parent.html").toString(Charsets.UTF_8).replace("__PLAYER_CONFIGURATION__", configuration)
                return result("text/html", body.toByteArray(), csp = authorCsp())
            }
            if (origin == authorOrigin && uri.path == "/avatar") {
                val file = environment.avatarFile(character.assetId) ?: error("角色头像不存在")
                return result("image/png", file.readBytes())
            }
            if (origin == authorOrigin && uri.path?.startsWith("/asset/") == true) {
                val asset = character.assets.find { it.id == uri.lastPathSegment } ?: error("角色资源不存在")
                val file = environment.assetFile(character.assetId, asset.id) ?: error("角色资源尚未准备")
                return result("image/${asset.extension.trimStart('.').ifBlank { "png" }}", file.readBytes())
            }
            error("未映射的本地网页资源：${uri.path?.take(120)}")
        }
        val value = uri.toString()
        require(uri.scheme in setOf("http", "https")) { "不支持的网页资源协议" }
        blockedMvuResponse(value)?.let { return it }
        return runBlocking {
            if (isImageRequest(request)) {
                val entry = environment.images.resolveForWeb(character.assetId, value)
                val file = environment.images.file(character.assetId, entry) ?: return@runBlocking result("image/svg+xml", MISSING_IMAGE)
                result(entry.mediaType ?: "image/png", file.readBytes())
            } else {
                val (entry, original) = environment.resources.resolve(conversationId, character.sourceSha256, value)
                if (entry.finalUrl != value) blockedMvuResponse(entry.finalUrl)?.let { return@runBlocking it }
                var bytes = original
                val mime = if (entry.mimeType == "application/octet-stream" && (uri.path?.endsWith(".js") == true || uri.path?.endsWith("/+esm") == true)) "application/javascript" else entry.mimeType
                if (mime in setOf("application/javascript", "text/javascript")) bytes = environment.scriptWithRedirectBase(bytes, value, entry.finalUrl)
                if (mime == "text/css" && value != entry.finalUrl) bytes = environment.cssWithRedirectBase(bytes.toString(Charsets.UTF_8), entry.finalUrl).toByteArray()
                result(mime, bytes)
            }
        }
    }

    private fun sendReadingStyle() = send(buildJsonObject {
        put("type", "appearance"); put("version", styleVersion)
    })

    private fun isImageRequest(request: WebResourceRequest): Boolean {
        val destination = request.requestHeaders.entries.find { it.key.equals("Sec-Fetch-Dest", true) }?.value
        if (!destination.isNullOrEmpty() && destination != "empty") return destination == "image"
        val accept = request.requestHeaders.entries.find { it.key.equals("Accept", true) }?.value.orEmpty()
        val uri = request.url
        return accept.startsWith("image/") || IMAGE_SUFFIX.containsMatchIn(uri.path.orEmpty()) ||
            uri.toString() == "$authorOrigin/avatar" ||
            environment.images.states.value[character.assetId]?.entries?.any { it.reference.uri == uri.toString() } == true
    }

    private fun blockedMvuResponse(address: String): WebResourceResponse? {
        val bundle = MvuBundle.from(address) ?: return null
        val reason = bundle.incompatibility ?: "网页直接请求了 MVU；请在角色助手脚本中独立导入，由播放器初始化变量"
        scope.launch { onFailure(reason) }
        return result("text/plain", "MVU module blocked".toByteArray(), status = 403)
    }

    private fun shellCsp() = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; frame-src $authorOrigin; img-src 'self' data:; base-uri 'none'; form-action 'none'"
    private fun authorCsp() = "default-src 'none'; script-src 'self' https: blob: 'unsafe-inline' 'unsafe-eval'; style-src 'self' https: 'unsafe-inline'; img-src https: http: data: blob:; font-src https: data:; connect-src https:; frame-src 'self' blob:; worker-src 'none'; object-src 'none'; base-uri https:; form-action 'none'"
    private fun result(mime: String, bytes: ByteArray, csp: String? = null, status: Int = 200): WebResourceResponse {
        val headers = mutableMapOf("Access-Control-Allow-Origin" to "*", "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store")
        csp?.let { headers["Content-Security-Policy"] = it }
        return WebResourceResponse(mime, "UTF-8", status, if (status == 200) "OK" else "Blocked", headers, ByteArrayInputStream(bytes))
    }
    fun release() {
        if (released) return
        released = true; scope.cancel(); frames.clear(); handled.clear(); inFlight.clear(); frameOperations.clear()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
            WebViewCompat.removeWebMessageListener(webView, "PlayerBridge")
        webView.stopLoading()
    }
    companion object {
        const val ROOT_ORIGIN = "https://player.invalid"
        private val IMAGE_SUFFIX = Regex("\\.(png|jpe?g|webp)$", RegexOption.IGNORE_CASE)
        private val MISSING_IMAGE = """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="36" viewBox="0 0 48 36">
            <title>图片暂不可用</title>
            <g fill="none" stroke="#858b90" stroke-width="2" stroke-linejoin="round">
              <rect x="10" y="7" width="28" height="22" rx="3"/>
              <circle cx="18" cy="14" r="2"/><path d="m12 26 8-8 5 5 4-4 7 7"/>
              <path d="m9 32 30-28" stroke-width="3"/>
            </g></svg>""".toByteArray(Charsets.UTF_8)
    }
}
