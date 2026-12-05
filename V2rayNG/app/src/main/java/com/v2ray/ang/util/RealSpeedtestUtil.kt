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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object RealSpeedtestUtil {
    data class SpeedMetrics(
        val dlMbps: Double,
        val ulMbps: Double
    ) {
        val totalMbps: Double
            get() = dlMbps + ulMbps
    }

    private data class PrecheckEntry(
        val guid: String,
        val configContent: String
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _resultsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val resultsFlow: StateFlow<Map<String, String>> = _resultsFlow.asStateFlow()

    private const val DL_BYTES = 1_048_576L
    private const val UL_BYTES = 524_288L
    private const val STALL_TIMEOUT_MS = 3500L
    private const val CONNECT_TIMEOUT_SEC = 5L
    private const val READ_WRITE_TIMEOUT_SEC = 5L
    private const val CALL_TIMEOUT_SEC = 18L
    private const val TCP_PRECHECK_TIMEOUT_MS = 1200
    private const val PRECHECK_CONCURRENCY = 6
    private const val PORT_READY_MAX_WAIT_MS = 600L

    private val dlRegex = Regex("DL:\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
    private val ulRegex = Regex("UL:\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)

    fun updateResult(guid: String, statusText: String) {
        _resultsFlow.update { current -> current + (guid to statusText) }
    }

    fun isGoodRealSpeedResult(statusText: String?): Boolean {
        if (statusText.isNullOrBlank()) return false
        if (statusText.startsWith("FAILED", ignoreCase = true) ||
            statusText.contains("Stalled", ignoreCase = true) ||
            statusText.contains("Starting", ignoreCase = true) ||
            statusText.contains("Testing", ignoreCase = true) ||
            statusText.contains("Checking", ignoreCase = true) ||
            statusText.contains("Queued", ignoreCase = true)
        ) {
            return false
        }
        val dl = dlRegex.find(statusText)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return false
        val ul = ulRegex.find(statusText)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return false
        return dl > 0.0 && ul > 0.0
    }

    fun testSingleAsync(context: Context, guid: String) {
        scope.launch {
            runRealSpeedTest(context.applicationContext, guid)
        }
    }

    fun testBatchAsync(context: Context, guids: List<String>, concurrency: Int = 1) {
        if (guids.isEmpty()) return
        val appContext = context.applicationContext
        val effectiveConcurrency = concurrency.coerceAtLeast(1)
        scope.launch {
            if (guids.size == 1) {
                runRealSpeedTest(appContext, guids.first())
                return@launch
            }

            guids.forEach { updateResult(it, "Checking...") }
            val aliveEntries = precheckAliveConfigs(appContext, guids)
            if (aliveEntries.isEmpty()) return@launch

            if (effectiveConcurrency == 1) {
                for (entry in aliveEntries) {
                    currentCoroutineContext().ensureActive()
                    runRealSpeedTest(appContext, entry.guid, prebuiltConfig = entry.configContent)
                }
            } else {
                val semaphore = Semaphore(effectiveConcurrency)
                aliveEntries.map { entry ->
                    async {
                        semaphore.withPermit {
                            runRealSpeedTest(appContext, entry.guid, prebuiltConfig = entry.configContent)
                        }
                    }
                }.awaitAll()
            }
        }
    }

    /**
     * Runs a fast parallel reachability pre-check to filter out dead configs quickly,
     * then tests all surviving configs sequentially (default concurrency = 1) from top to bottom
     * without parallel bandwidth contention, and returns the GUID of the config with the
     * highest upload speed (DL > 0 and UL > 0, using DL as tie-breaker).
     */
    suspend fun testGroupBestResult(
        context: Context,
        guids: List<String>,
        concurrency: Int = 1
    ): String? {
        if (guids.isEmpty()) return null
        val appContext = context.applicationContext
        val effectiveConcurrency = concurrency.coerceAtLeast(1)
        val previousResults = _resultsFlow.value
        val finishedGuids = ConcurrentHashMap.newKeySet<String>()
        val validMetrics = ConcurrentHashMap<String, SpeedMetrics>()

        guids.forEach { updateResult(it, "Checking...") }

        try {
            withContext(Dispatchers.IO) {
                val aliveEntries = precheckAliveConfigs(
                    context = appContext,
                    guids = guids,
                    onFailed = { failedGuid -> finishedGuids.add(failedGuid) }
                )

                if (aliveEntries.isEmpty()) return@withContext

                if (effectiveConcurrency == 1) {
                    for (entry in aliveEntries) {
                        currentCoroutineContext().ensureActive()
                        val metrics = runRealSpeedTest(
                            context = appContext,
                            guid = entry.guid,
                            prebuiltConfig = entry.configContent
                        )
                        finishedGuids.add(entry.guid)
                        if (metrics != null && metrics.dlMbps > 0.0 && metrics.ulMbps > 0.0) {
                            validMetrics[entry.guid] = metrics
                        }
                    }
                } else {
                    coroutineScope {
                        val semaphore = Semaphore(effectiveConcurrency)
                        aliveEntries.map { entry ->
                            async(Dispatchers.IO) {
                                semaphore.withPermit {
                                    val metrics = runRealSpeedTest(
                                        context = appContext,
                                        guid = entry.guid,
                                        prebuiltConfig = entry.configContent
                                    )
                                    finishedGuids.add(entry.guid)
                                    if (metrics != null && metrics.dlMbps > 0.0 && metrics.ulMbps > 0.0) {
                                        validMetrics[entry.guid] = metrics
                                    }
                                }
                            }
                        }.awaitAll()
                    }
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

        // Select the config with the highest upload speed (with download speed as tie-breaker) among all valid results.
        return guids
            .mapNotNull { guid -> validMetrics[guid]?.let { guid to it } }
            .maxWithOrNull(
                compareBy<Pair<String, SpeedMetrics>> { it.second.ulMbps }
                    .thenBy { it.second.dlMbps }
            )
            ?.first
    }

    /**
     * Filters out dead or unreachable configs in parallel using a lightweight TCP + real-delay probe.
     * Preserves the original top-to-bottom order of surviving configs.
     */
    private suspend fun precheckAliveConfigs(
        context: Context,
        guids: List<String>,
        onFailed: ((String) -> Unit)? = null
    ): List<PrecheckEntry> {
        CoreNativeManager.initCoreEnv(context)
        val testUrl = SettingsManager.getDelayTestUrl()
        val aliveMap = ConcurrentHashMap<String, PrecheckEntry>()

        coroutineScope {
            val semaphore = Semaphore(PRECHECK_CONCURRENCY)
            guids.map { guid ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        val profile = MmkvManager.decodeServerConfig(guid)
                        if (profile == null) {
                            updateResult(guid, "FAILED: Invalid config")
                            onFailed?.invoke(guid)
                            return@withPermit
                        }

                        // Fast TCP connect probe rejects unreachable TCP servers in ~1.2s without starting core.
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
                            val tcpDelay = SpeedtestManager.socketConnectTime(server, port, TCP_PRECHECK_TIMEOUT_MS)
                            if (tcpDelay < 0L) {
                                updateResult(guid, "FAILED: Unreachable")
                                onFailed?.invoke(guid)
                                return@withPermit
                            }
                        }

                        currentCoroutineContext().ensureActive()
                        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                        if (!configResult.status || configResult.content.isBlank()) {
                            updateResult(guid, "FAILED: Invalid config")
                            onFailed?.invoke(guid)
                            return@withPermit
                        }

                        val delay = RealPingExecutionLimiter.run(profile.configType) {
                            CoreNativeManager.measureOutboundDelay(configResult.content, testUrl)
                        }
                        if (delay < 0L) {
                            updateResult(guid, "FAILED: Unreachable")
                            onFailed?.invoke(guid)
                            return@withPermit
                        }

                        updateResult(guid, "Queued (${delay}ms)...")
                        aliveMap[guid] = PrecheckEntry(guid = guid, configContent = configResult.content)
                    }
                }
            }.awaitAll()
        }

        // Preserve top-to-bottom order from the input list.
        return guids.mapNotNull { aliveMap[it] }
    }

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

        emit("Starting core...")
        var controller: libv2ray.CoreController? = null
        try {
            currentCoroutineContext().ensureActive()
            CoreNativeManager.initCoreEnv(context)

            val rawConfig = prebuiltConfig ?: run {
                val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                if (!configResult.status || configResult.content.isBlank()) {
                    emit("FAILED: Invalid config")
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
            waitForLocalPortReady(socksPort)

            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            val client = OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(READ_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(READ_WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

            currentCoroutineContext().ensureActive()
            emit("Testing DL...")
            val dlMbps = measureDownload(client)
            if (dlMbps <= 0.0) {
                emit("FAILED: DL Stalled/Timeout")
                return null
            }

            currentCoroutineContext().ensureActive()
            val dlFormatted = String.format(java.util.Locale.US, "%.2f", dlMbps)
            emit("DL: $dlFormatted Mbps | Testing UL...")
            val ulMbps = measureUpload(client)
            if (ulMbps <= 0.0) {
                emit("FAILED: UL Stalled")
                return null
            }

            val ulFormatted = String.format(java.util.Locale.US, "%.2f", ulMbps)
            emit("DL: $dlFormatted Mbps | UL: $ulFormatted Mbps")
            return SpeedMetrics(dlMbps = dlMbps, ulMbps = ulMbps)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "RealSpeedtest failed for $guid", e)
            val msg = e.message?.take(28) ?: "Connection error"
            emit("FAILED: $msg")
            return null
        } finally {
            try {
                if (controller?.isRunning == true) {
                    controller.stopLoop()
                }
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun waitForLocalPortReady(port: Int, maxWaitMs: Long = PORT_READY_MAX_WAIT_MS) {
        val deadlineNs = System.nanoTime() + maxWaitMs * 1_000_000L
        while (System.nanoTime() < deadlineNs) {
            currentCoroutineContext().ensureActive()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 40)
                }
                return
            } catch (_: IOException) {
                kotlinx.coroutines.delay(25)
            }
        }
    }

    private fun measureDownload(client: OkHttpClient): Double {
        val req = Request.Builder()
            .url("https://speed.cloudflare.com/__down?bytes=$DL_BYTES")
            .header("User-Agent", "Mozilla/5.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1.0
            val body = resp.body ?: return -1.0
            val source = body.source()
            val buffer = ByteArray(16384)
            var totalRead = 0L
            val startNs = System.nanoTime()
            var lastProgressNs = startNs

            while (true) {
                val read = source.read(buffer)
                val nowNs = System.nanoTime()
                if (read == -1) break
                if (read > 0) {
                    totalRead += read
                    lastProgressNs = nowNs
                } else if ((nowNs - lastProgressNs) / 1_000_000L > STALL_TIMEOUT_MS) {
                    return -1.0
                }
            }
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            if (totalRead < 65536L || elapsedSec <= 0.0) return -1.0
            return (totalRead * 8.0) / (elapsedSec * 1_000_000.0)
        }
    }

    private fun measureUpload(client: OkHttpClient): Double {
        val chunk = ByteArray(16384) { 0x41 }
        val uploadBody = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = UL_BYTES
            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                var lastProgressNs = System.nanoTime()
                while (written < UL_BYTES) {
                    val toWrite = minOf(chunk.size.toLong(), UL_BYTES - written).toInt()
                    sink.write(chunk, 0, toWrite)
                    sink.flush()
                    written += toWrite
                    val nowNs = System.nanoTime()
                    if ((nowNs - lastProgressNs) / 1_000_000L > STALL_TIMEOUT_MS) {
                        throw IOException("Upload stalled")
                    }
                    lastProgressNs = nowNs
                }
            }
        }

        val req = Request.Builder()
            .url("https://speed.cloudflare.com/__up")
            .post(uploadBody)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        val startNs = System.nanoTime()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1.0
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            if (elapsedSec <= 0.0) return -1.0
            return (UL_BYTES * 8.0) / (elapsedSec * 1_000_000.0)
        }
    }
}
