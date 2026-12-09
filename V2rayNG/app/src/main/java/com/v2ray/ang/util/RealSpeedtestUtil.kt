package com.v2ray.ang.util

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.service.RealPingExecutionLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.roundToLong

object RealSpeedtestUtil {
    enum class GroupTestPhase {
        PRECHECKING,
        TESTING,
    }

    data class SpeedMetrics(
        val avgDelayMs: Long,
        val jitterMs: Long
    ) {
        val scoreMs: Long
            get() = avgDelayMs + jitterMs
    }

    private data class PrecheckEntry(
        val guid: String,
        val configContent: String?
    )

    private const val DEFAULT_DELAY_TEST_URL = "https://www.gstatic.com/generate_204"
    private const val SAMPLE_COUNT = 5
    private const val SAMPLE_PAUSE_MS = 200L
    private const val REQUEST_TIMEOUT_SEC = 5L
    private const val MAX_ALLOWED_JITTER_MS = 1000L
    private const val PORT_READY_MAX_WAIT_MS = 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _resultsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val resultsFlow: StateFlow<Map<String, String>> = _resultsFlow.asStateFlow()

    private val baseHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().build()
    }

    private val pingRegex = Regex("Ping:\\s*(\\d+)\\s*ms", RegexOption.IGNORE_CASE)
    private val jitterRegex = Regex("Jitter:\\s*(\\d+)\\s*ms", RegexOption.IGNORE_CASE)

    fun updateResult(guid: String, statusText: String) {
        _resultsFlow.update { current -> current + (guid to statusText) }
    }

    fun isGoodRealSpeedResult(statusText: String?): Boolean {
        if (statusText.isNullOrBlank()) return false
        if (statusText.startsWith("FAILED", ignoreCase = true) ||
            statusText.contains("Unstable", ignoreCase = true) ||
            statusText.contains("Starting", ignoreCase = true) ||
            statusText.contains("Testing", ignoreCase = true) ||
            statusText.contains("Checking", ignoreCase = true) ||
            statusText.contains("Queued", ignoreCase = true)
        ) {
            return false
        }
        val avgDelay = pingRegex.find(statusText)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
        val jitter = jitterRegex.find(statusText)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
        return avgDelay > 0L && jitter in 0L..MAX_ALLOWED_JITTER_MS
    }

    fun testSingleAsync(context: Context, guid: String) {
        scope.launch {
            runRealSpeedTest(context.applicationContext, guid)
        }
    }

    fun testBatchAsync(
        context: Context,
        guids: List<String>,
        @Suppress("UNUSED_PARAMETER") concurrency: Int = 1
    ) {
        if (guids.isEmpty()) return
        val appContext = context.applicationContext
        scope.launch {
            if (guids.size == 1) {
                runRealSpeedTest(appContext, guids.first())
                return@launch
            }

            val entriesToTest = if (SettingsManager.isSpeedtestPrecheckEnabled()) {
                guids.forEach { updateResult(it, "Checking...") }
                precheckAliveConfigs(appContext, guids)
            } else {
                guids.forEach { updateResult(it, "Queued...") }
                guids.map { PrecheckEntry(guid = it, configContent = null) }
            }
            if (entriesToTest.isEmpty()) return@launch

            // Enforce sequential testing (concurrency = 1) from top to bottom.
            for (entry in entriesToTest) {
                currentCoroutineContext().ensureActive()
                runRealSpeedTest(appContext, entry.guid, prebuiltConfig = entry.configContent)
            }
        }
    }

    /**
     * Optionally runs a lightweight reachability pre-check to filter out dead configs,
     * then sequentially tests all surviving configs one by one from top to bottom
     * using the 5-sample real delay and jitter check.
     * Waits until all configs finish testing and returns the GUID with the lowest
     * combined latency and jitter score (avgDelayMs + jitterMs).
     */
    suspend fun testGroupBestResult(
        context: Context,
        guids: List<String>,
        @Suppress("UNUSED_PARAMETER") concurrency: Int = 1,
        onProgress: ((phase: GroupTestPhase, completed: Int, total: Int) -> Unit)? = null
    ): String? {
        if (guids.isEmpty()) return null
        val appContext = context.applicationContext
        val precheckEnabled = SettingsManager.isSpeedtestPrecheckEnabled()
        val previousResults = _resultsFlow.value
        val finishedGuids = ConcurrentHashMap.newKeySet<String>()
        val validMetrics = ConcurrentHashMap<String, SpeedMetrics>()

        guids.forEach { updateResult(it, if (precheckEnabled) "Checking..." else "Queued...") }

        try {
            withContext(Dispatchers.IO) {
                val entriesToTest = if (precheckEnabled) {
                    val precheckCompleted = AtomicInteger(0)
                    onProgress?.invoke(GroupTestPhase.PRECHECKING, 0, guids.size)
                    precheckAliveConfigs(
                        context = appContext,
                        guids = guids,
                        onFailed = { failedGuid -> finishedGuids.add(failedGuid) },
                        onChecked = {
                            onProgress?.invoke(
                                GroupTestPhase.PRECHECKING,
                                precheckCompleted.incrementAndGet(),
                                guids.size
                            )
                        }
                    )
                } else {
                    guids.map { PrecheckEntry(guid = it, configContent = null) }
                }

                if (entriesToTest.isEmpty()) return@withContext

                val testedCount = AtomicInteger(0)
                onProgress?.invoke(GroupTestPhase.TESTING, 0, entriesToTest.size)

                // Enforce sequential testing (concurrency = 1) from top to bottom.
                for (entry in entriesToTest) {
                    currentCoroutineContext().ensureActive()
                    val metrics = runRealSpeedTest(
                        context = appContext,
                        guid = entry.guid,
                        prebuiltConfig = entry.configContent
                    )
                    finishedGuids.add(entry.guid)
                    if (metrics != null && metrics.avgDelayMs > 0L && metrics.jitterMs <= MAX_ALLOWED_JITTER_MS) {
                        validMetrics[entry.guid] = metrics
                    }
                    onProgress?.invoke(
                        GroupTestPhase.TESTING,
                        testedCount.incrementAndGet(),
                        entriesToTest.size
                    )
                }
            }
        } finally {
            _resultsFlow.update { current ->
                val mutable = current.toMutableMap()
                guids.forEach { guid ->
                    if (!finishedGuids.contains(guid)) {
                        val prev = previousResults[guid]
                        if (prev != null) {
                            mutable[guid] = prev
                        } else {
                            mutable.remove(guid)
                        }
                    }
                }
                mutable
            }
        }

        val comparator = compareBy<Pair<String, SpeedMetrics>> { it.second.scoreMs }
            .thenBy { it.second.avgDelayMs }
            .thenBy { it.second.jitterMs }

        return guids
            .mapNotNull { guid -> validMetrics[guid]?.let { guid to it } }
            .minWithOrNull(comparator)
            ?.first
    }

    /**
     * Filters out dead or unreachable configs in parallel using a lightweight TCP and real-delay probe.
     * Preserves the original top-to-bottom order of surviving configs.
     */
    private suspend fun precheckAliveConfigs(
        context: Context,
        guids: List<String>,
        onFailed: ((String) -> Unit)? = null,
        onChecked: (() -> Unit)? = null
    ): List<PrecheckEntry> {
        CoreNativeManager.initCoreEnv(context)
        val testUrl = resolveDelayTestUrl()
        val precheckConcurrency = SettingsManager.getSpeedtestPrecheckConcurrency()
        val tcpTimeoutMs = SettingsManager.getSpeedtestTcpPrecheckTimeoutMs()
        val aliveMap = ConcurrentHashMap<String, PrecheckEntry>()

        coroutineScope {
            val semaphore = Semaphore(precheckConcurrency)
            guids.map { guid ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        try {
                            val profile = MmkvManager.decodeServerConfig(guid)
                            if (profile == null) {
                                updateResult(guid, "FAILED")
                                onFailed?.invoke(guid)
                                return@withPermit
                            }

                            // Fast TCP connect probe rejects unreachable TCP servers without starting core.
                            val canUseTcpPrecheck = !profile.configType.isComplexType() &&
                                profile.configType != EConfigType.HYSTERIA2 &&
                                profile.configType != EConfigType.WIREGUARD &&
                                profile.configType != EConfigType.MASQUE &&
                                profile.alpn?.contains("h3", ignoreCase = true) != true &&
                                profile.server.isNotNullEmpty() &&
                                profile.serverPort?.toIntOrNull() != null

                            if (canUseTcpPrecheck) {
                                val server = profile.server.orEmpty()
                                val port = profile.serverPort.orEmpty().toInt()
                                val tcpDelay = SpeedtestManager.socketConnectTime(server, port, tcpTimeoutMs)
                                if (tcpDelay < 0L) {
                                    updateResult(guid, "FAILED")
                                    onFailed?.invoke(guid)
                                    return@withPermit
                                }
                            }

                            currentCoroutineContext().ensureActive()
                            val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                            if (!configResult.status || configResult.content.isBlank()) {
                                updateResult(guid, "FAILED")
                                onFailed?.invoke(guid)
                                return@withPermit
                            }

                            val measuredDelay = RealPingExecutionLimiter.run(profile.configType) {
                                CoreNativeManager.measureOutboundDelay(configResult.content, testUrl)
                            }
                            if (measuredDelay < 0L) {
                                updateResult(guid, "FAILED")
                                onFailed?.invoke(guid)
                                return@withPermit
                            }

                            updateResult(guid, "Queued (${measuredDelay}ms)...")
                            aliveMap[guid] = PrecheckEntry(guid = guid, configContent = configResult.content)
                        } finally {
                            onChecked?.invoke()
                        }
                    }
                }
            }.awaitAll()
        }

        // Preserve top-to-bottom order from the input list.
        return guids.mapNotNull { aliveMap[it] }
    }

    /**
     * Starts the core once for the given config, sends 5 consecutive HTTP GET requests
     * with a 200ms pause between requests and a 5-second timeout per request, enforces
     * 0% packet loss and jitter <= 1000ms, and emits the formatted latency/jitter status.
     */
    suspend fun runRealSpeedTest(
        context: Context,
        guid: String,
        onStatusUpdate: ((String) -> Unit)? = null,
        prebuiltConfig: String? = null
    ): SpeedMetrics? {
        fun emit(text: String) {
            updateResult(guid, text)
            onStatusUpdate?.invoke(text)
        }

        val testUrl = resolveDelayTestUrl()

        emit("Starting core...")
        var controller: libv2ray.CoreController? = null
        var client: OkHttpClient? = null
        try {
            currentCoroutineContext().ensureActive()
            CoreNativeManager.initCoreEnv(context)

            val rawConfig = prebuiltConfig ?: run {
                val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                if (!configResult.status || configResult.content.isBlank()) {
                    emit("FAILED")
                    return null
                }
                configResult.content
            }

            val socksPort = Utils.findRandomFreePort()
            val gson = Gson()
            val rootObj = gson.fromJson(rawConfig, JsonObject::class.java)

            val socksInbound = JsonObject().apply {
                addProperty("tag", "speedtest-socks-in")
                addProperty("port", socksPort)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "socks")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                    addProperty("udp", false)
                })
            }
            val inbounds = JsonArray().apply { add(socksInbound) }
            rootObj.add("inbounds", inbounds)
            val patchedJson = gson.toJson(rootObj)

            controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun shutdown(): Long = 0L
                override fun startup(): Long = 0L
                override fun onEmitStatus(l: Long, s: String?): Long = 0L
            })
            controller.startLoop(patchedJson, 0)
            if (!waitForLocalPortReady(socksPort)) {
                emit("FAILED")
                return null
            }

            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            client = baseHttpClient.newBuilder()
                .proxy(proxy)
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .connectTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

            val latencies = LongArray(SAMPLE_COUNT)
            for (index in 0 until SAMPLE_COUNT) {
                currentCoroutineContext().ensureActive()
                emit("Testing (${index + 1}/$SAMPLE_COUNT)...")

                val sampleDelayMs = measureSingleHttpDelay(client, testUrl)
                if (sampleDelayMs < 0L) {
                    // Require 0% packet loss across all 5 samples.
                    emit("FAILED")
                    return null
                }
                latencies[index] = sampleDelayMs

                if (index < SAMPLE_COUNT - 1) {
                    delay(SAMPLE_PAUSE_MS)
                }
            }

            val avgDelayMs = (latencies.sum().toDouble() / latencies.size).roundToLong().coerceAtLeast(1L)
            val minDelayMs = latencies.min()
            val maxDelayMs = latencies.max()
            val jitterMs = (maxDelayMs - minDelayMs).coerceAtLeast(0L)

            if (jitterMs > MAX_ALLOWED_JITTER_MS) {
                emit("FAILED: Unstable")
                return null
            }

            emit("Ping: ${avgDelayMs}ms | Jitter: ${jitterMs}ms")
            return SpeedMetrics(avgDelayMs = avgDelayMs, jitterMs = jitterMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "RealSpeedtest failed for $guid", e)
            emit("FAILED")
            return null
        } finally {
            try {
                client?.connectionPool?.evictAll()
            } catch (_: Exception) {
            }
            try {
                if (controller?.isRunning == true) {
                    controller.stopLoop()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveDelayTestUrl(): String {
        val configured = SettingsManager.getDelayTestUrl().trim()
        return if (configured.startsWith("http://", ignoreCase = true) ||
            configured.startsWith("https://", ignoreCase = true)
        ) {
            configured
        } else {
            DEFAULT_DELAY_TEST_URL
        }
    }

    private suspend fun waitForLocalPortReady(
        port: Int,
        maxWaitMs: Long = PORT_READY_MAX_WAIT_MS
    ): Boolean {
        val deadlineNs = System.nanoTime() + maxWaitMs * 1_000_000L
        while (System.nanoTime() < deadlineNs) {
            currentCoroutineContext().ensureActive()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 40)
                }
                return true
            } catch (_: IOException) {
                delay(25)
            }
        }
        return false
    }

    private suspend fun measureSingleHttpDelay(client: OkHttpClient, url: String): Long {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "Mozilla/5.0")
            .header("Cache-Control", "no-cache")
            .header("Connection", "close")
            .build()

        val startNs = System.nanoTime()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(-1L)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                        if (continuation.isActive) {
                            continuation.resume(if (resp.isSuccessful) elapsedMs else -1L)
                        }
                    }
                }
            })
        }
    }
}
