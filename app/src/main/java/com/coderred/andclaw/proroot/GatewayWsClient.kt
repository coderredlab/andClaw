package com.coderred.andclaw.proroot

import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun isGatewayReadinessResponse(statusCode: Int, body: String): Boolean {
    if (statusCode != 200) return false
    return try {
        val payload = JSONObject(body)
        payload.opt("ready") == true && payload.optJSONArray("failing")?.length() == 0
    } catch (_: org.json.JSONException) {
        false
    }
}

/**
 * 게이트웨이 WebSocket JSON-RPC 클라이언트.
 *
 * 프로토콜:
 * - 요청: {"type":"req","id":"<uuid>","method":"<method>","params":{...}}
 * - 응답: {"type":"res","id":"<id>","ok":true,"payload":{...}}
 * - 이벤트: {"type":"event","event":"<name>","payload":{...}}
 */
class GatewayWsClient(
    private val prorootManager: ProrootManager,
    private val usesTls: Boolean = false,
) {

    companion object {
        private const val TAG = "GatewayWsClient"
        private const val GATEWAY_PROTOCOL_VERSION = 4
        private const val MAX_CLI_OUTPUT_CHARS = 1_000_000
        private val METHOD_NAME_REGEX = Regex("^[A-Za-z0-9_.-]+$")
        private val GATEWAY_STATUS_CALL_MUTEX = Mutex()
    }

    data class WhatsAppChannelSnapshot(
        val accountId: String?,
        val configured: Boolean?,
        val linked: Boolean?,
        val running: Boolean?,
        val connected: Boolean?,
        val reconnectAttempts: Int?,
        val lastError: String?,
    ) {
        /** 401/logged out 반복 루프 상태인지 판정 */
        val is401Loop: Boolean
            get() {
                if (connected != false) return false
                val error = lastError?.trim()?.lowercase().orEmpty()
                return error.contains("401") ||
                    error.contains("unauthorized") ||
                    error.contains("logged out") ||
                    error.contains("connection failure")
            }
    }

    /** 로컬 loopback TLS 통신 시 self-signed 인증서를 trust하도록 OkHttpClient.Builder를 설정한다. */
    private fun OkHttpClient.Builder.applyLoopbackTlsTrust(): OkHttpClient.Builder {
        val trustAllCerts = arrayOf<javax.net.ssl.TrustManager>(
            object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
            },
        )
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
        sslContext.init(null, trustAllCerts, java.security.SecureRandom())
        sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as javax.net.ssl.X509TrustManager)
        hostnameVerifier { _, _ -> true }
        return this
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .apply { if (usesTls) applyLoopbackTlsTrust() }
        .build()

    private class Connection {
        val opened = CompletableDeferred<Boolean>()
        // Published before newWebSocket(): this deferred also identifies the connection epoch.
        val challenge = CompletableDeferred<String>()
        val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        var socket: WebSocket? = null
        var handshakeJob: Job? = null
    }

    private val connectMutex = Mutex()
    private val connectionLock = Any()
    private var currentConnection: Connection? = null
    @Volatile
    private var lastCallErrorMessage: String? = null
    @Volatile
    private var lastCallGatewayMessage: String? = null

    fun getLastCallErrorMessage(): String? {
        val msg = lastCallErrorMessage?.trim().orEmpty()
        return msg.ifBlank { null }
    }

    fun getLastCallGatewayMessage(): String? {
        val msg = lastCallGatewayMessage?.trim().orEmpty()
        return msg.ifBlank { null }
    }

    /**
     * openclaw.json에서 gateway.auth.token을 읽어 반환한다.
     */
    fun getAuthToken(): String {
        val configFile = File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
        if (!configFile.exists()) return ""
        return try {
            val json = JSONObject(configFile.readText())
            json.optJSONObject("gateway")?.optJSONObject("auth")?.optString("token", "") ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * WebSocket 연결 + connect 핸드셰이크.
     * @return 연결 성공 여부
     */
    suspend fun connect(
        openTimeoutMs: Long = 10_000L,
        handshakeTimeoutMs: Long = 30_000L,
    ): Boolean = connectMutex.withLock {
        val token = getAuthToken()
        Log.d(TAG, "connect: tokenPresent=${token.isNotBlank()}")
        if (token.isBlank()) return@withLock false

        close()
        val connection = Connection()
        synchronized(connectionLock) {
            currentConnection = connection
        }
        var authenticated = false
        try {
            val wsUrl = if (usesTls) "wss://127.0.0.1:18789" else "ws://127.0.0.1:18789"
            val originUrl = if (usesTls) "https://localhost:18789" else "http://localhost:18789"
            val request = Request.Builder()
                .url(wsUrl)
                .header("Origin", originUrl)
                .build()
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(connectionLock) {
                        if (currentConnection?.challenge !== connection.challenge) return
                        connection.socket = webSocket
                        connection.opened.complete(true)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleMessage(connection, text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closeConnection(connection, IOException("WebSocket connection failed"), cancel = true)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closeConnection(connection, IOException("WebSocket closing ($code)"))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closeConnection(connection, IOException("WebSocket closed ($code)"))
                }
            })
            synchronized(connectionLock) {
                if (currentConnection?.challenge === connection.challenge) {
                    connection.socket = socket
                } else {
                    socket.cancel()
                }
            }
            val opened = withTimeoutOrNull(openTimeoutMs.coerceAtLeast(250L)) {
                connection.opened.await()
            } ?: false
            if (!opened) return@withLock false

            val handshakeBudgetMs = handshakeTimeoutMs.coerceAtLeast(250L)
            authenticated = supervisorScope {
                val handshake = async(start = CoroutineStart.LAZY) {
                    withTimeoutOrNull(handshakeBudgetMs) {
                        val nonce = connection.challenge.await()
                        val params = JSONObject().apply {
                            put("minProtocol", GATEWAY_PROTOCOL_VERSION)
                            put("maxProtocol", GATEWAY_PROTOCOL_VERSION)
                            put("client", JSONObject().apply {
                                put("id", "openclaw-control-ui")
                                put("version", "dev")
                                put("platform", "android")
                                put("mode", "ui")
                            })
                            put("role", "operator")
                            put("scopes", JSONArray().apply {
                                put("operator.read")
                                put("operator.write")
                                put("operator.admin")
                            })
                            put("auth", JSONObject().put("token", token))
                        }
                        val device = createDeviceAuthProof(params, nonce, handshakeBudgetMs)
                            ?: return@withTimeoutOrNull false
                        params.put("device", device)
                        callOnConnection(connection, "connect", params, handshakeBudgetMs) != null
                    } == true
                }
                synchronized(connectionLock) {
                    if (currentConnection?.challenge === connection.challenge) {
                        connection.handshakeJob = handshake
                    } else {
                        handshake.cancel()
                    }
                }
                try {
                    handshake.await()
                } catch (cancelled: CancellationException) {
                    // close() cancels only this child; cancellation from our caller still propagates.
                    currentCoroutineContext().ensureActive()
                    false
                } finally {
                    synchronized(connectionLock) {
                        connection.handshakeJob = null
                    }
                }
            }
            authenticated = authenticated && synchronized(connectionLock) {
                currentConnection?.challenge === connection.challenge
            }
            authenticated
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unconfirmed: StartupCommandTerminationException) {
            throw unconfirmed
        } catch (error: Exception) {
            // Neither signing diagnostics nor connection parameters may expose the token.
            Log.w(TAG, "connect: handshake failed (${error.javaClass.simpleName})")
            false
        } finally {
            if (!authenticated) closeConnection(connection, cancel = true)
        }
    }

    private suspend fun createDeviceAuthProof(
        params: JSONObject,
        nonce: String,
        timeoutMs: Long,
    ): JSONObject? = withContext(Dispatchers.IO) {
        if (!hasNodeCompatPatchFile()) return@withContext null
        val rootDirectory = File(prorootManager.rootfsDir, "root")
        var script: File? = null
        var request: File? = null
        var terminationConfirmed = true
        try {
            script = File.createTempFile(".andclaw-gateway-device-", ".mjs", rootDirectory)
            Os.chmod(script.absolutePath, 0x180) // 0600, before writing any content.
            script.writeText(buildOpenClawGatewayDeviceAuthScript())
            request = File.createTempFile(".andclaw-gateway-device-", ".json", rootDirectory)
            Os.chmod(request.absolutePath, 0x180)
            request.writeText(JSONObject().put("connect", params).put("nonce", nonce).toString())
            coroutineContext.ensureActive()
            val lifetime = StartupCommandLifetime().apply {
                bindJob(checkNotNull(coroutineContext[Job]))
            }
            val result = prorootManager.executeWithResult(
                command = "export NODE_OPTIONS='--require /root/.openclaw-patch.js' && " +
                    "${ProrootManager.OPENCLAW_NODE_BIN} '/root/${script.name}' '/root/${request.name}'",
                timeoutMs = timeoutMs,
                captureViaTempFile = true,
                startupLifetime = lifetime,
            ) ?: return@withContext null
            if (result.timedOut || result.exitCode != 0) return@withContext null
            parseDeviceAuthProofFromOutput(result.output, nonce)
        } catch (unconfirmed: StartupCommandTerminationException) {
            terminationConfirmed = false
            throw unconfirmed
        } finally {
            if (terminationConfirmed) {
                request?.delete()
                script?.delete()
            }
        }
    }

    internal fun parseDeviceAuthProofFromOutput(output: String, nonce: String): JSONObject? {
        val device = parseJsonObjectFromOutput(output)?.optJSONObject("device") ?: return null
        val id = device.opt("id") as? String ?: return null
        val publicKey = device.opt("publicKey") as? String ?: return null
        val signature = device.opt("signature") as? String ?: return null
        val signedAt = device.opt("signedAt")
        if (id.isBlank() || publicKey.isBlank() || signature.isBlank() || nonce.isBlank() ||
            device.opt("nonce") != nonce ||
            (signedAt !is Long && signedAt !is Int) || (signedAt as Number).toLong() <= 0L
        ) return null
        return JSONObject()
            .put("id", id)
            .put("publicKey", publicKey)
            .put("signature", signature)
            .put("signedAt", signedAt)
            .put("nonce", nonce)
    }

    suspend fun probeGatewayHealth(timeoutMs: Long = 8_000L): Boolean {
        val normalizedTimeout = timeoutMs.coerceIn(2_000L, 20_000L)
        return try {
            withTimeoutOrNull(normalizedTimeout) {
                withContext(Dispatchers.IO) {
                    probeGatewayHealthViaHttp(normalizedTimeout)
                }
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    internal suspend fun probeGatewayReadiness(authToken: String, timeoutMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(if (usesTls) "https://127.0.0.1:18789/readyz" else "http://127.0.0.1:18789/readyz")
                .apply {
                    if (authToken.isNotBlank()) header("Authorization", "Bearer $authToken")
                }
                .build()
            val call = client.newCall(request)
            call.timeout().timeout(timeoutMs.coerceIn(1L, 20_000L), TimeUnit.MILLISECONDS)
            try {
                call.execute().use { response ->
                    response.code == 200 &&
                        isGatewayReadinessResponse(response.code, response.body?.string().orEmpty())
                }
            } catch (_: IOException) {
                false
            }
        }

    private fun probeGatewayHealthViaHttp(timeoutMs: Long): Boolean {
        val token = readGatewayAuthToken()
        val client = OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .apply { if (usesTls) applyLoopbackTlsTrust() }
            .build()
        val request = Request.Builder()
            .url(if (usesTls) "https://127.0.0.1:18789/health" else "http://127.0.0.1:18789/health")
            .apply {
                if (!token.isNullOrBlank()) {
                    addHeader("Authorization", "Bearer $token")
                }
            }
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readGatewayAuthToken(): String? {
        return runCatching {
            val configFile = java.io.File(prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
            if (!configFile.exists()) return null
            val json = org.json.JSONObject(configFile.readText())
            json.optJSONObject("gateway")
                ?.optJSONObject("auth")
                ?.optString("token", "")
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * RPC 메서드를 호출하고 응답을 기다린다.
     * @param method RPC 메서드 이름
     * @param params 파라미터 (빈 JSONObject 가능)
     * @param timeoutMs 타임아웃 (밀리초)
     * @return 성공 시 payload JSONObject, 실패 시 null
     */
    suspend fun call(
        method: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 30_000L,
    ): JSONObject? {
        val connection = synchronized(connectionLock) { currentConnection }
        if (connection == null) {
            lastCallErrorMessage = "WebSocket not connected"
            return null
        }
        return callOnConnection(connection, method, params, timeoutMs)
    }

    private suspend fun callOnConnection(
        connection: Connection,
        method: String,
        params: JSONObject,
        timeoutMs: Long,
    ): JSONObject? {
        lastCallErrorMessage = null
        lastCallGatewayMessage = null
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        val request = JSONObject().apply {
            put("type", "req")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val sent = synchronized(connectionLock) {
            val socket = connection.socket
            if (currentConnection?.challenge !== connection.challenge || socket == null) {
                false
            } else {
                connection.pendingRequests[id] = deferred
                socket.send(request.toString())
            }
        }
        if (!sent) {
            synchronized(connectionLock) { connection.pendingRequests.remove(id) }
            lastCallErrorMessage = "WebSocket not connected"
            return null
        }
        return try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            }.also {
                if (it == null) lastCallErrorMessage = "WebSocket request timed out"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            lastCallErrorMessage = error.message
            Log.w(TAG, "call($method) failed: ${error.message}")
            null
        } finally {
            synchronized(connectionLock) { connection.pendingRequests.remove(id) }
        }
    }

    /**
     * WebSocket RPC를 우선 시도하고 실패 시 CLI 폴백으로 호출한다.
     */
    private suspend fun callPreferWebSocket(
        method: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 30_000L,
        cliTimeoutMs: Long = timeoutMs,
    ): JSONObject? {
        // WebSocket이 이미 연결되어 있으면 사용, 아니면 CLI로 직행.
        // 새 WebSocket 연결은 시도하지 않는다 — connect()는 QR 플로우 등
        // 장기 세션에서 호출자가 명시적으로 수행한다.
        if (synchronized(connectionLock) { currentConnection?.socket != null }) {
            val result = call(method, params, timeoutMs)
            if (result != null) return result
        }
        return callViaGatewayCli(method, params, timeoutMs = cliTimeoutMs)
    }

    /**
     * WhatsApp QR 로그인을 시작한다.
     * @return QR 데이터 URL (data:image/png;base64,... 또는 일반 문자열), 실패 시 null
     */
    suspend fun startWhatsAppLogin(
        force: Boolean = false,
        timeoutMs: Long = 70_000L,
    ): String? {
        val params = JSONObject().apply {
            if (force) put("force", true)
            put("timeoutMs", timeoutMs)
        }
        val result = callPreferWebSocket(
            "web.login.start",
            params,
            timeoutMs = timeoutMs + 10_000L,
        )

        Log.d(TAG, "startWhatsAppLogin result: ${result?.toString()?.take(300)}")
        val qrDataUrl = extractQrDataUrl(result)
        if (result != null && qrDataUrl == null) {
            lastCallErrorMessage = extractGatewayMessage(result) ?: "Gateway response missing qrDataUrl"
        }
        return qrDataUrl
    }

    suspend fun logoutChannel(channelId: String, accountId: String = "default"): Boolean {
        val safeChannel = channelId.trim()
        if (safeChannel.isBlank()) {
            lastCallErrorMessage = "Invalid channel id"
            return false
        }

        val params = JSONObject().apply {
            put("channel", safeChannel)
            put("accountId", accountId)
        }
        val result = callPreferWebSocket("channels.logout", params, timeoutMs = 40_000L) ?: return false

        if (!result.has("loggedOut")) {
            lastCallErrorMessage = extractGatewayMessage(result) ?: "Gateway response missing loggedOut"
            return false
        }

        val loggedOut = result.optBoolean("loggedOut", false)
        if (!loggedOut) {
            lastCallErrorMessage = extractGatewayMessage(result) ?: "Channel logout failed"
        }
        return loggedOut
    }

    fun isLastCallWhatsAppAlreadyLinked(): Boolean {
        val message = lastCallErrorMessage ?: return false
        return message.contains("already linked", ignoreCase = true)
    }

    fun isLastCallWhatsAppRestartRequired(): Boolean {
        val message = lastCallErrorMessage ?: return false
        return message.contains("status=515", ignoreCase = true) ||
            message.contains("code 515", ignoreCase = true) ||
            message.contains("restart required", ignoreCase = true) ||
            message.contains("unknown stream errored", ignoreCase = true)
    }

    /**
     * 이전 로그인 시도가 비정상 종료되며 registered=false 상태의 creds가 남아 있으면 정리한다.
     * 이 상태는 재시도 시 515/401 루프를 유발할 수 있다.
     *
     * @return stale creds를 삭제했으면 true
     */
    fun purgeStaleWhatsAppCredsIfNeeded(force: Boolean = false): Boolean {
        val rootfs = prorootManager.rootfsDir ?: return false
        val credsRoot = File(rootfs, "root/.openclaw/credentials/whatsapp")
        val defaultCredsFile = File(credsRoot, "default/creds.json")
        if (!defaultCredsFile.exists()) return false

        val isRegistered = runCatching {
            val json = JSONObject(defaultCredsFile.readText())
            json.optBoolean("registered", true)
        }.getOrDefault(true)
        if (!force && isRegistered) return false

        val deleted = runCatching {
            credsRoot.deleteRecursively()
        }.getOrDefault(false)

        if (deleted) {
            lastCallErrorMessage = if (force) {
                "Purged WhatsApp credentials for fresh login"
            } else {
                "Purged stale unregistered WhatsApp credentials"
            }
        }
        return deleted
    }

    /**
     * WhatsApp 로그인 완료를 대기한다.
     * @return 연결 성공 여부
     */
    suspend fun waitWhatsAppLogin(timeoutMs: Long = 120_000L): Boolean {
        val result = callViaGatewayCli(
            "web.login.wait",
            JSONObject().apply { put("timeoutMs", timeoutMs) },
            timeoutMs = timeoutMs + 10_000L,
        )
        if (result == null) {
            val waitFailureMessage = lastCallErrorMessage
            val connectedAfterNull = runCatching {
                isWhatsAppChannelConnected(probe = false) == true
            }.getOrDefault(false)
            if (!connectedAfterNull && !waitFailureMessage.isNullOrBlank()) {
                lastCallErrorMessage = waitFailureMessage
            }
            return connectedAfterNull
        }

        val gatewayMessage = extractGatewayMessage(result)
        lastCallGatewayMessage = gatewayMessage
        val connected = parseWebLoginWaitConnected(result) ?: false
        if (connected) return true
        if (isDefinitiveWebLoginWaitSuccessMessage(gatewayMessage)) {
            val connectedAfterSuccessMessage = runCatching {
                isWhatsAppChannelConnected(probe = false) == true
            }.getOrDefault(false)
            if (connectedAfterSuccessMessage) return true
        }
        if (!connected) {
            if (isImmediateWebLoginWaitFailureMessage(gatewayMessage)) {
                lastCallErrorMessage = gatewayMessage ?: "WhatsApp login not completed"
                return false
            }
            val connectedAfterFailure = runCatching {
                isWhatsAppChannelConnected(probe = false) == true
            }.getOrDefault(false)
            if (connectedAfterFailure) {
                return true
            }
            lastCallErrorMessage = gatewayMessage ?: "WhatsApp login not completed"
        }
        return connected
    }

    suspend fun ensureWhatsAppLoginIsolation(): Boolean {
        val snapshot = getWhatsAppChannelSnapshot(probe = false) ?: return false
        val error = snapshot.lastError?.trim()?.lowercase().orEmpty()
        val hasAuthFailureSignal =
            error.contains("connection failure") ||
                error.contains("unauthorized") ||
                error.contains("status=401") ||
                error.contains("not linked") ||
                error.contains("conflict")
        val isFlapping =
            snapshot.running == true &&
                snapshot.connected == false &&
                (hasAuthFailureSignal || (snapshot.linked == true && (snapshot.reconnectAttempts ?: 0) > 0))
        if (!isFlapping) return false
        val targetAccountId = snapshot.accountId?.takeIf { it.isNotBlank() } ?: "default"
        return logoutChannel("whatsapp", accountId = targetAccountId)
    }

    suspend fun getWhatsAppChannelSnapshot(
        probe: Boolean = true,
        statusTimeoutMs: Long? = null,
    ): WhatsAppChannelSnapshot? {
        val normalizedTimeoutMs = (statusTimeoutMs ?: if (probe) 10_000L else 5_000L)
            .coerceIn(1_000L, 20_000L)
        val params = JSONObject().apply {
            put("probe", probe)
            put("timeoutMs", normalizedTimeoutMs)
        }
        val callTimeoutMs = (normalizedTimeoutMs + 5_000L).coerceAtMost(25_000L)
        val result = callPreferWebSocket("channels.status", params, timeoutMs = callTimeoutMs)
            ?: return null
        return parseWhatsAppChannelSnapshot(result)
    }

    suspend fun isWhatsAppLikelyUnlinkedState(probe: Boolean = true): Boolean {
        val snapshot = getWhatsAppChannelSnapshot(probe) ?: return false
        val error = snapshot.lastError?.trim()?.lowercase().orEmpty()
        return snapshot.connected == false &&
            snapshot.running == false &&
            (
                error.contains("not linked") ||
                    error.contains("connection failure") ||
                    error.contains("unauthorized") ||
                    error.contains("status=401") ||
                    error.contains("401")
                )
    }

    suspend fun isWhatsAppChannelConnected(
        probe: Boolean = true,
        statusTimeoutMs: Long? = null,
    ): Boolean? {
        val snapshot = getWhatsAppChannelSnapshot(probe, statusTimeoutMs) ?: return null

        snapshot.connected?.let { return it }

        // Conservative fallback: require linked=true and running=true together.
        if (snapshot.linked != null) {
            val linked = snapshot.linked
            if (linked == false) return false
            val running = snapshot.running ?: false
            return linked == true && running
        }
        return null
    }

    private fun parseWhatsAppChannelSnapshot(result: JSONObject): WhatsAppChannelSnapshot? {
        val channelAccounts = result.optJSONObject("channelAccounts") ?: return null
        val whatsappAccounts = channelAccounts.optJSONArray("whatsapp") ?: return null
        if (whatsappAccounts.length() == 0) {
            return WhatsAppChannelSnapshot(
                accountId = null,
                configured = false,
                linked = false,
                running = false,
                connected = false,
                reconnectAttempts = 0,
                lastError = "not linked",
            )
        }

        val defaultAccountId = result.optJSONObject("channelDefaultAccountId")
            ?.optString("whatsapp")
            ?.takeIf { it.isNotBlank() }
        val snapshot = if (defaultAccountId != null) {
            (0 until whatsappAccounts.length())
                .mapNotNull { index -> whatsappAccounts.optJSONObject(index) }
                .firstOrNull { it.optString("accountId") == defaultAccountId }
                ?: whatsappAccounts.optJSONObject(0)
        } else {
            whatsappAccounts.optJSONObject(0)
        } ?: return null

        val connected = if (snapshot.has("connected")) snapshot.optBoolean("connected", false) else null
        val linked = if (snapshot.has("linked")) snapshot.optBoolean("linked", false) else null
        val running = if (snapshot.has("running")) snapshot.optBoolean("running", false) else null
        val configured = if (snapshot.has("configured")) snapshot.optBoolean("configured", false) else null
        val reconnectAttempts = if (snapshot.has("reconnectAttempts")) snapshot.optInt("reconnectAttempts", 0) else null
        val lastError = snapshot.optString("lastError").trim().ifBlank { null }

        return WhatsAppChannelSnapshot(
            accountId = snapshot.optString("accountId").ifBlank { defaultAccountId },
            configured = configured,
            linked = linked,
            running = running,
            connected = connected,
            reconnectAttempts = reconnectAttempts,
            lastError = lastError,
        )
    }

    /**
     * WebSocket 연결을 닫는다.
     */
    fun close() {
        val connection = synchronized(connectionLock) { currentConnection } ?: return
        closeConnection(connection)
    }

    private fun closeConnection(
        connection: Connection,
        error: IOException = IOException("Client closed"),
        cancel: Boolean = false,
    ) {
        var handshakeJob: Job? = null
        val socket = synchronized(connectionLock) {
            if (currentConnection?.challenge !== connection.challenge) return
            currentConnection = null
            handshakeJob = connection.handshakeJob
            connection.opened.complete(false)
            connection.challenge.completeExceptionally(error)
            connection.pendingRequests.values.forEach { it.completeExceptionally(error) }
            connection.pendingRequests.clear()
            connection.socket
        }
        handshakeJob?.cancel()
        if (cancel) socket?.cancel() else socket?.close(1000, "Client closing")
    }

    private fun handleMessage(connection: Connection, text: String) {
        try {
            val json = JSONObject(text)
            synchronized(connectionLock) {
                if (currentConnection?.challenge !== connection.challenge) return
                when (json.optString("type")) {
                    "event" -> if (json.optString("event") == "connect.challenge") {
                        val nonce = json.optJSONObject("payload")?.opt("nonce") as? String
                        if (nonce.isNullOrBlank()) {
                            connection.challenge.completeExceptionally(
                                IOException("Gateway device challenge is missing a nonce"),
                            )
                        } else {
                            connection.challenge.complete(nonce)
                        }
                    }
                    "res" -> {
                        val id = json.optString("id")
                        val deferred = connection.pendingRequests.remove(id) ?: return
                        if (json.optBoolean("ok", false)) {
                            deferred.complete(json.optJSONObject("payload") ?: JSONObject())
                        } else {
                            val error = json.optJSONObject("error")?.optString("message") ?: "Unknown error"
                            deferred.completeExceptionally(IOException(error))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Malformed JSON cannot advance a handshake.
        }
    }

    private suspend fun callViaGatewayCli(
        method: String,
        params: JSONObject,
        timeoutMs: Long,
    ): JSONObject? {
        lastCallErrorMessage = null
        lastCallGatewayMessage = null
        val safeMethod = method.takeIf { METHOD_NAME_REGEX.matches(it) } ?: run {
            lastCallErrorMessage = "Invalid RPC method: $method"
            return null
        }

        val executeCall: suspend () -> JSONObject? = call@{
            lastCallErrorMessage = null
            lastCallGatewayMessage = null
            if (!hasNodeCompatPatchFile()) {
                lastCallErrorMessage = "Missing runtime patch file: /root/.openclaw-patch.js"
                return@call null
            }
            val paramsArg = escapeSingleQuotedShell(params.toString())
            val token = getAuthToken()
            val tokenArg = token.takeIf { it.isNotBlank() }?.let { " --token '${escapeSingleQuotedShell(it)}'" } ?: ""
            val profileBootstrap = buildCliProfileBootstrap()
            val envBootstrap = buildGatewayCliEnvBootstrap(readConfigEnvVarNames())
            val cliBootstrap =
                "OPENCLAW_BIN=\"\"; " +
                    "if [ -x /usr/local/bin/openclaw ]; then OPENCLAW_BIN=/usr/local/bin/openclaw; " +
                    "elif command -v openclaw >/dev/null 2>&1; then OPENCLAW_BIN=\"$(command -v openclaw)\"; " +
                    "else echo '{\"ok\":false,\"error\":{\"message\":\"openclaw binary not found\"}}'; exit 127; fi;"
            val wsScheme = if (usesTls) "wss" else "ws"
            val attempts = listOf(
                // Fallback without profile bootstrap for environments where profile scripts are broken.
                "$envBootstrap $cliBootstrap \"\$OPENCLAW_BIN\" gateway call $safeMethod --url $wsScheme://127.0.0.1:18789$tokenArg --timeout $timeoutMs --params '$paramsArg' --json",
                // Loopback fallback without profile bootstrap.
                "$envBootstrap $cliBootstrap \"\$OPENCLAW_BIN\" gateway call $safeMethod --url $wsScheme://localhost:18789$tokenArg --timeout $timeoutMs --params '$paramsArg' --json",
                // Last-resort with profile bootstrap.
                "$profileBootstrap $envBootstrap $cliBootstrap \"\$OPENCLAW_BIN\" gateway call $safeMethod --url $wsScheme://127.0.0.1:18789$tokenArg --timeout $timeoutMs --params '$paramsArg' --json",
            )

            var lastFailureMessage: String? = null
            for ((index, command) in attempts.withIndex()) {
                val result = executeWithResultCancellable(command, timeoutMs = timeoutMs + 10_000L)
                if (result == null) {
                    lastFailureMessage = "CLI call failed to execute"
                    Log.w(TAG, "callViaGatewayCli($safeMethod): attempt=${index + 1} executeWithResult returned null")
                    continue
                }
                if (result.timedOut) {
                    lastFailureMessage = "CLI call timed out"
                    Log.w(TAG, "callViaGatewayCli($safeMethod): attempt=${index + 1} timed out")
                    continue
                }

                val output = result.output.trim()
                if (result.exitCode != 0) {
                    // 일부 환경에서는 gateway가 JSON payload를 정상 출력한 뒤에도
                    // 래퍼 프로세스가 SIGKILL(137)로 종료될 수 있다.
                    // 이 경우 payload를 버리고 재시도하면 복구 반응이 늦어진다.
                    val parsedOnNonZeroExit = parseJsonObjectFromOutput(output)
                    if (parsedOnNonZeroExit != null) {
                        val unwrappedOnNonZeroExit = unwrapGatewayCliResponseOnNonZeroExit(parsedOnNonZeroExit)
                        if (unwrappedOnNonZeroExit != null) {
                            Log.w(
                                TAG,
                                "callViaGatewayCli($safeMethod): attempt=${index + 1} exitCode=${result.exitCode} with successful envelope payload; accepting response",
                            )
                            return@call unwrappedOnNonZeroExit
                        }
                        lastFailureMessage = getLastCallErrorMessage() ?: extractCliFailureReason(output)
                        if (shouldAbortCliRetry(safeMethod, lastFailureMessage)) {
                            lastCallErrorMessage = lastFailureMessage ?: "Gateway CLI returned error"
                            return@call null
                        }
                    }

                    val reason = extractCliFailureReason(output)
                    lastFailureMessage = reason ?: if (result.exitCode == 127) {
                        "openclaw binary not found"
                    } else {
                        "CLI call failed (exit=${result.exitCode})"
                    }
                    Log.w(
                        TAG,
                        "callViaGatewayCli($safeMethod): attempt=${index + 1} failed exitCode=${result.exitCode}, output=${output.take(300)}",
                    )
                    if (shouldAbortCliRetry(safeMethod, lastFailureMessage)) {
                        lastCallErrorMessage = lastFailureMessage
                        return@call null
                    }
                    continue
                }

                if (output.isBlank()) {
                    lastFailureMessage = "CLI call returned empty output"
                    Log.w(TAG, "callViaGatewayCli($safeMethod): attempt=${index + 1} empty output")
                    continue
                }

                val parsed = parseJsonObjectFromOutput(output)
                if (parsed == null) {
                    lastFailureMessage = "Failed to parse CLI JSON response"
                    Log.w(TAG, "callViaGatewayCli($safeMethod): attempt=${index + 1} JSON parse failed, output=${output.take(300)}")
                    continue
                }

                val unwrapped = unwrapGatewayCliResponse(parsed)
                if (unwrapped == null) {
                    lastFailureMessage = getLastCallErrorMessage() ?: "Gateway CLI returned error"
                    if (shouldAbortCliRetry(safeMethod, lastFailureMessage)) {
                        lastCallErrorMessage = lastFailureMessage
                        return@call null
                    }
                    continue
                }
                return@call unwrapped
            }

            lastCallErrorMessage = lastFailureMessage ?: "CLI call failed"
            return@call null
        }

        if (safeMethod == "channels.status") {
            val lockRequestedAt = System.currentTimeMillis()
            return GATEWAY_STATUS_CALL_MUTEX.withLock {
                val waitedMs = System.currentTimeMillis() - lockRequestedAt
                if (waitedMs > 200L) {
                    Log.i(TAG, "callViaGatewayCli(channels.status): waited ${waitedMs}ms for status lock")
                }
                executeCall()
            }
        }

        return executeCall()
    }

    /**
     * openclaw 설정 JSON들에서 `${ENV_NAME}` 형태로 참조하는 env 키를 수집한다.
     * gateway call CLI는 config를 파싱하므로, 이 키들이 비어 있으면 MissingEnvVarError가 발생할 수 있다.
     */
    private fun readConfigEnvVarNames(): Set<String> {
        val regex = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)[^}]*\}""")
        val envVars = linkedSetOf<String>()
        val openclawDir = File(prorootManager.rootfsDir, "root/.openclaw")
        if (!openclawDir.exists()) return envVars

        val candidateFiles = linkedSetOf<File>().apply {
            add(File(openclawDir, "openclaw.json"))
            val agentsDir = File(openclawDir, "agents")
            if (agentsDir.exists()) {
                agentsDir.walkTopDown()
                    .maxDepth(8)
                    .filter {
                        it.isFile &&
                            it.extension.equals("json", ignoreCase = true) &&
                            it.length() <= 2_000_000L &&
                            !it.invariantSeparatorsPath.contains("/sessions/")
                    }
                    .forEach { add(it) }
            }
        }

        candidateFiles.forEach { file ->
            if (!file.exists()) return@forEach
            val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
            regex.findAll(text).forEach { match ->
                envVars.add(match.groupValues[1])
            }
        }

        return envVars
    }

    /**
     * CLI RPC에서 config env 치환 실패를 막기 위해 기본 env를 선주입한다.
     * 이미 값이 설정된 경우 `${VAR:-fallback}` 패턴으로 기존 값을 유지한다.
     */
    private fun buildGatewayCliEnvBootstrap(configEnvVars: Set<String>): String {
        val knownEnvVars = linkedSetOf(
            "TELEGRAM_BOT_TOKEN",
            "DISCORD_BOT_TOKEN",
            "OPENROUTER_API_KEY",
            "OPENAI_API_KEY",
            "ANTHROPIC_API_KEY",
            "GOOGLE_API_KEY",
            "GEMINI_API_KEY",
            "BRAVE_API_KEY",
            "BRAVE_SEARCH_API_KEY",
            "OPENCLAW_GATEWAY_TOKEN",
            "NODE_OPTIONS",
            "UV_USE_IO_URING",
            "PLAYWRIGHT_BROWSERS_PATH",
            "HOME",
            "PATH",
            "LANG",
        )
        val fallbackByEnv = mapOf(
            "UV_USE_IO_URING" to "0",
            "PLAYWRIGHT_BROWSERS_PATH" to "/root/.cache/ms-playwright",
            "HOME" to "/root",
            "PATH" to "/usr/local/bin:/usr/bin:/bin",
            "LANG" to "C.UTF-8",
        )

        val allEnvVars = linkedSetOf<String>().apply {
            addAll(knownEnvVars)
            addAll(configEnvVars)
        }

        val baseExports = allEnvVars
            .filterNot { it == "NODE_OPTIONS" }
            .joinToString(" ") { envName ->
            val fallback = fallbackByEnv[envName] ?: "__andclaw_env_placeholder__"
            "export $envName=\"${'$'}{" + envName + ":-${escapeDoubleQuotedShell(fallback)}}\";"
        }
        val nodeOptionsExport =
            "if [ -n \"${'$'}{NODE_OPTIONS:-}\" ]; then " +
                "case \" ${'$'}NODE_OPTIONS \" in " +
                "*\" --require /root/.openclaw-patch.js \"*) ;; " +
                "*) export NODE_OPTIONS=\"--require /root/.openclaw-patch.js ${'$'}NODE_OPTIONS\" ;; " +
                "esac; " +
                "else export NODE_OPTIONS=\"--require /root/.openclaw-patch.js\"; fi;"

        return "$baseExports $nodeOptionsExport"
    }

    private fun buildCliProfileBootstrap(): String {
        // bash 전용 rc(.bashrc/.bash_profile)는 /bin/sh에서 `shopt` 등으로 실패해
        // QR 로그인 RPC 초기 시도를 불필요하게 지연시킬 수 있다.
        // CLI 호출에는 POSIX profile만 로드한다.
        return "for f in /etc/profile /root/.profile; do if [ -f \"\$f\" ] && /bin/sh -n \"\$f\" >/dev/null 2>&1; then . \"\$f\" || true; fi; done;"
    }

    private fun hasNodeCompatPatchFile(): Boolean {
        val patchFile = File(prorootManager.rootfsDir, "root/.openclaw-patch.js")
        return patchFile.exists() && patchFile.length() > 0
    }

    private suspend fun executeWithResultCancellable(
        command: String,
        timeoutMs: Long,
    ): ProrootManager.CommandResult? = withContext(Dispatchers.IO) {
        val cmd = prorootManager.buildProrootCommand(command)
        val env = prorootManager.buildEnvironment(
            mapOf(
                "HOME" to "/root",
                "PATH" to "/usr/local/bin:/usr/bin:/bin",
                "LANG" to "C.UTF-8",
                "UV_USE_IO_URING" to "0",
                "PLAYWRIGHT_BROWSERS_PATH" to "/root/.cache/ms-playwright",
            ),
        )

        val process = try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment().putAll(env)
            prorootManager.startNativeProcess(pb)
        } catch (_: Exception) {
            return@withContext null
        }

        val outputBuffer = StringBuilder()
        val outputReader = thread(start = true, isDaemon = true, name = "gateway-cli-reader") {
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val read = reader.read(chunk)
                        if (read <= 0) break
                        synchronized(outputBuffer) {
                            outputBuffer.append(chunk, 0, read)
                            if (outputBuffer.length > MAX_CLI_OUTPUT_CHARS) {
                                // Keep tail chunk so the final JSON response is preserved even on noisy logs.
                                outputBuffer.delete(0, outputBuffer.length - MAX_CLI_OUTPUT_CHARS)
                            }
                        }
                    }
                }
            }
        }

        fun readCapturedOutput(): String {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_000)
            while (outputReader.isAlive && System.nanoTime() < deadlineNs) {
                outputReader.join(100)
            }
            return synchronized(outputBuffer) { outputBuffer.toString().trim() }
        }

        val startedAt = System.nanoTime()
        try {
            while (true) {
                coroutineContext.ensureActive()

                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    return@withContext ProrootManager.CommandResult(
                        exitCode = process.exitValue(),
                        output = readCapturedOutput(),
                        timedOut = false,
                    )
                }

                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                if (elapsedMs >= timeoutMs) {
                    process.destroyForcibly()
                    process.waitFor(1000, TimeUnit.MILLISECONDS)
                    return@withContext ProrootManager.CommandResult(
                        exitCode = -1,
                        output = readCapturedOutput(),
                        timedOut = true,
                    )
                }
            }
        } catch (e: CancellationException) {
            process.destroyForcibly()
            process.waitFor(1000, TimeUnit.MILLISECONDS)
            readCapturedOutput()
            throw e
        } catch (_: Exception) {
            process.destroyForcibly()
            process.waitFor(1000, TimeUnit.MILLISECONDS)
            readCapturedOutput()
            return@withContext null
        }

        return@withContext null
    }

    private fun parseJsonObjectFromOutput(output: String): JSONObject? {
        if (output.isBlank()) return null
        val normalizedOutput = stripAnsiEscapes(output).trim()
        if (normalizedOutput.isBlank()) return null

        runCatching { JSONObject(normalizedOutput) }
            .onSuccess { return it }

        // CLI output may include non-JSON logs before the final JSON payload.
        val lineCandidates = normalizedOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toList()
            .asReversed()
            .mapNotNull { line ->
                runCatching { JSONObject(line) }.getOrNull()
            }
        lineCandidates.firstOrNull { looksLikeGatewayJson(it) }?.let { return it }
        lineCandidates.firstOrNull()?.let { return it }

        val first = normalizedOutput.indexOf('{')
        val last = normalizedOutput.lastIndexOf('}')
        if (first >= 0 && last > first) {
            val candidate = normalizedOutput.substring(first, last + 1)
            runCatching { JSONObject(candidate) }
                .onSuccess { return it }
        }

        return null
    }

    private fun looksLikeGatewayJson(json: JSONObject): Boolean {
        return json.has("ok") ||
            json.has("payload") ||
            json.has("error") ||
            json.has("qrDataUrl") ||
            json.has("qr_data_url")
    }

    internal fun unwrapGatewayCliResponseOnNonZeroExit(raw: JSONObject): JSONObject? {
        return unwrapGatewayCliResponse(raw, allowRawPayload = false)
    }

    private fun unwrapGatewayCliResponse(
        raw: JSONObject,
        allowRawPayload: Boolean = true,
    ): JSONObject? {
        val looksEnvelope = raw.has("ok") && (raw.has("payload") || raw.has("error") || raw.has("id"))
        if (!looksEnvelope) {
            if (allowRawPayload) return raw
            val message = findGatewayMessage(raw)
            if (!message.isNullOrBlank()) {
                lastCallErrorMessage = message
            }
            return null
        }

        val ok = raw.optBoolean("ok", false)
        if (!ok) {
            val message = raw.optJSONObject("error")?.optString("message").orEmpty()
            lastCallErrorMessage = message.ifBlank { "Gateway CLI returned error" }
            return null
        }

        val payloadObj = raw.optJSONObject("payload")
        return payloadObj ?: JSONObject()
    }

    private fun extractCliFailureReason(output: String): String? {
        if (output.isBlank()) return null

        val parsed = parseJsonObjectFromOutput(output)
        if (parsed != null) {
            val errObj = parsed.optJSONObject("error")
            val errMsg = errObj?.optString("message").orEmpty().trim()
            if (errMsg.isNotBlank()) return errMsg

            val msg = parsed.optString("message").trim()
            if (msg.isNotBlank()) return msg
        }

        return stripAnsiEscapes(output).lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            ?.take(200)
    }

    private fun extractQrDataUrl(result: JSONObject?): String? {
        if (result == null) return null
        return findQrDataUrl(result)
    }

    private fun extractGatewayMessage(result: JSONObject?): String? {
        if (result == null) return null
        return findGatewayMessage(result)
    }

    internal fun parseWebLoginWaitConnected(result: JSONObject): Boolean? {
        if (!result.has("connected")) return null
        return result.optBoolean("connected", false)
    }

    internal fun isLikelyLinkedGatewayMessage(message: String?): Boolean {
        val normalized = message?.trim()?.lowercase().orEmpty()
        if (normalized.isBlank()) return false
        if (normalized.contains("not linked")) return false
        return normalized.contains("linked")
    }

    private fun shouldAbortCliRetry(method: String, failureMessage: String?): Boolean {
        val normalizedMethod = method.trim().lowercase()
        if (normalizedMethod != "web.login.wait") return false
        return isImmediateWebLoginWaitFailureMessage(failureMessage)
    }

    private fun isImmediateWebLoginWaitFailureMessage(message: String?): Boolean {
        val normalized = message?.trim()?.lowercase().orEmpty()
        if (normalized.isBlank()) return false
        return normalized.contains("status=515") ||
            normalized.contains("code 515") ||
            normalized.contains("restart required") ||
            normalized.contains("unknown stream errored") ||
            normalized.contains("no active whatsapp login in progress")
    }

    private fun isDefinitiveWebLoginWaitSuccessMessage(message: String?): Boolean {
        val normalized = message?.trim()?.lowercase().orEmpty()
        if (normalized.isBlank()) return false
        return normalized.contains("web session ready") ||
            normalized.contains("linked after restart") ||
            normalized.contains("already linked") ||
            normalized.contains("login complete")
    }

    private fun findGatewayMessage(node: JSONObject): String? {
        val message = node.optString("message").trim()
        if (message.isNotBlank()) return message

        val errorObject = node.optJSONObject("error")
        if (errorObject != null) {
            val errorMessage = errorObject.optString("message").trim()
            if (errorMessage.isNotBlank()) return errorMessage
        }

        val wrappers = listOf("payload", "result", "data", "response")
        for (wrapper in wrappers) {
            val child = node.optJSONObject(wrapper) ?: continue
            val found = findGatewayMessage(child)
            if (found != null) return found
        }

        return null
    }

    private fun findQrDataUrl(node: JSONObject): String? {
        val qrKeys = listOf("qrDataUrl", "qr_data_url", "qrDataURL", "qr", "qrUrl", "dataUrl")
        for (key in qrKeys) {
            val value = node.optString(key).ifBlank { null }
            if (value != null) return value
        }

        val wrappers = listOf("payload", "result", "data", "response")
        for (wrapper in wrappers) {
            val child = node.optJSONObject(wrapper) ?: continue
            val found = findQrDataUrl(child)
            if (found != null) return found
        }

        return null
    }

    private fun escapeSingleQuotedShell(value: String): String {
        return value.replace("'", "'\"'\"'")
    }

    private fun escapeDoubleQuotedShell(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
    }

    private fun stripAnsiEscapes(value: String): String {
        // Strip ANSI CSI sequences that may appear in CLI logs and break JSON parsing.
        return value.replace(Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]"), "")
    }
}
