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
import java.util.concurrent.atomic.AtomicInteger

object RealSpeedtestUtil {
    enum class GroupTestPhase {
        PRECHECKING,
        TESTING,
    }

    data class SpeedMetrics(
        val dlMbps: Double,
        val ulMbps: Double
    ) {
        val totalMbps: Double
            get() = dlMbps + ulMbps
    }

    private data class PrecheckEntry(
        val guid: String,
        val configContent: String?
    )

    private data class StoredResult(
        val detailedText: String,
        val simpleText: String
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storedResults = ConcurrentHashMap<String, StoredResult>()
    private val _resultsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val resultsFlow: StateFlow<Map<String, String>> = _resultsFlow.asStateFlow()

    private const val PORT_READY_MAX_WAIT_MS = 600L
    private const val LABEL_APPROVED = "Approved"
    private const val LABEL_FAILED = "Failed"

    private val dlRegex = Regex("DL:\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
    private val ulRegex = Regex("UL:\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)

    fun updateResult(guid: String, statusText: String) {
        updateResult(guid, detailedText = statusText, simpleText = statusText)
    }

    private fun updateResult(
        guid: String,
        detailedText: String,
        simpleText: String,
        showDetails: Boolean = SettingsManager.isSpeedtestShowSpeedValues()
    ) {
        storedResults[guid] = StoredResult(detailedText = detailedText, simpleText = simpleText)
        val display = if (showDetails) detailedText else simpleText
        _resultsFlow.update { current -> current + (guid to display) }
    }

    /**
     * Re-renders already stored test statuses immediately when the user toggles
     * whether numeric download/upload speeds are displayed.
     */
    fun refreshDisplayedResults(showDetails: Boolean = SettingsManager.isSpeedtestShowSpeedValues()) {
        _resultsFlow.update { current ->
            if (current.isEmpty()) return@update current
            current.mapValues { (guid, existing) ->
                val stored = storedResults[guid] ?: return@mapValues existing
                if (showDetails) stored.detailedText else stored.simpleText
            }
        }
    }

    fun isGoodRealSpeedResult(statusText: String?): Boolean {
        if (statusText.isNullOrBlank()) return false
        if (statusText.equals(LABEL_APPROVED, ignoreCase = true)) return true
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

    fun testBatchAsync(
        context: Context,
        guids: List<String>,
        concurrency: Int = SettingsManager.getSpeedtestConcurrency()
    ) {
        if (guids.isEmpty()) return
        val appContext = context.applicationContext
        val effectiveConcurrency = concurrency.coerceAtLeast(1)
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

            if (effectiveConcurrency == 1) {
                for (entry in entriesToTest) {
                    currentCoroutineContext().ensureActive()
                    runRealSpeedTest(appContext, entry.guid, prebuiltConfig = entry.configContent)
                }
            } else {
                val semaphore = Semaphore(effectiveConcurrency)
                entriesToTest.map { entry ->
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
     * Optionally runs a fast parallel reachability pre-check to filter out dead configs,
     * then tests all surviving configs using configured concurrency (default 1, sequential top-to-bottom),
     * and returns the GUID of the best config according to the configured selection mode
     * (default: highest upload speed, with DL > 0 and UL > 0).
     */
    suspend fun testGroupBestResult(
        context: Context,
        guids: List<String>,
        concurrency: Int = SettingsManager.getSpeedtestConcurrency(),
        onProgress: ((phase: GroupTestPhase, completed: Int, total: Int) -> Unit)? = null
    ): String? {
        if (guids.isEmpty()) return null
        val appContext = context.applicationContext
        val effectiveConcurrency = concurrency.coerceAtLeast(1)
        val precheckEnabled = SettingsManager.isSpeedtestPrecheckEnabled()
        val selectionMode = SettingsManager.getSpeedtestSelectionMode()
        val previousResults = _resultsFlow.value
        val previousStored = guids.mapNotNull { guid -> storedResults[guid]?.let { guid to it } }.toMap()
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

                if (effectiveConcurrency == 1) {
                    for (entry in entriesToTest) {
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
                        onProgress?.invoke(
                            GroupTestPhase.TESTING,
                            testedCount.incrementAndGet(),
                            entriesToTest.size
                        )
                    }
                } else {
                    coroutineScope {
                        val semaphore = Semaphore(effectiveConcurrency)
                        entriesToTest.map { entry ->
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
                                    onProgress?.invoke(
                                        GroupTestPhase.TESTING,
                                        testedCount.incrementAndGet(),
                                        entriesToTest.size
                                    )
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
                        val prevStored = previousStored[guid]
                        if (prevStored != null) {
                            storedResults[guid] = prevStored
                        } else {
                            storedResults.remove(guid)
                        }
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

        val comparator: Comparator<Pair<String, SpeedMetrics>> = when (selectionMode) {
            "download" -> compareBy<Pair<String, SpeedMetrics>> { it.second.dlMbps }
                .thenBy { it.second.ulMbps }

            "total" -> compareBy<Pair<String, SpeedMetrics>> { it.second.totalMbps }
                .thenBy { it.second.ulMbps }
                .thenBy { it.second.dlMbps }

            else -> compareBy<Pair<String, SpeedMetrics>> { it.second.ulMbps }
                .thenBy { it.second.dlMbps }
        }

        return guids
            .mapNotNull { guid -> validMetrics[guid]?.let { guid to it } }
            .maxWithOrNull(comparator)
            ?.first
    }

    /**
     * Filters out dead or unreachable configs in parallel using a lightweight TCP + real-delay probe.
     * Preserves the original top-to-bottom order of surviving configs.
     */
    private suspend fun precheckAliveConfigs(
        context: Context,
        guids: List<String>,
        onFailed: ((String) -> Unit)? = null,
        onChecked: (() -> Unit)? = null
    ): List<PrecheckEntry> {
        CoreNativeManager.initCoreEnv(context)
        val testUrl = SettingsManager.getDelayTestUrl()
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
                                updateResult(guid, detailedText = "FAILED: Invalid config", simpleText = LABEL_FAILED)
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
                                    updateResult(guid, detailedText = "FAILED: Unreachable", simpleText = LABEL_FAILED)
                                    onFailed?.invoke(guid)
                                    return@withPermit
                                }
                            }

                            currentCoroutineContext().ensureActive()
                            val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                            if (!configResult.status || configResult.content.isBlank()) {
                                updateResult(guid, detailedText = "FAILED: Invalid config", simpleText = LABEL_FAILED)
                                onFailed?.invoke(guid)
                                return@withPermit
                            }

                            val delay = RealPingExecutionLimiter.run(profile.configType) {
                                CoreNativeManager.measureOutboundDelay(configResult.content, testUrl)
                            }
                            if (delay < 0L) {
                                updateResult(guid, detailedText = "FAILED: Unreachable", simpleText = LABEL_FAILED)
                                onFailed?.invoke(guid)
                                return@withPermit
                            }

                            updateResult(guid, detailedText = "Queued (${delay}ms)...", simpleText = "Queued...")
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

    suspend fun runRealSpeedTest(
        context: Context,
        guid: String,
        onStatusUpdate: ((String) -> Unit)? = null,
        prebuiltConfig: String? = null
    ): SpeedMetrics? {
        fun emit(detailedText: String, simpleText: String = detailedText) {
            val showDetails = SettingsManager.isSpeedtestShowSpeedValues()
            updateResult(guid, detailedText = detailedText, simpleText = simpleText, showDetails = showDetails)
            onStatusUpdate?.invoke(if (showDetails) detailedText else simpleText)
        }

        val dlBytes = SettingsManager.getSpeedtestDownloadBytes()
        val ulBytes = SettingsManager.getSpeedtestUploadBytes()
        val connectTimeoutSec = SettingsManager.getSpeedtestConnectTimeoutSec()
        val rwTimeoutSec = SettingsManager.getSpeedtestReadWriteTimeoutSec()
        val callTimeoutSec = SettingsManager.getSpeedtestCallTimeoutSec()
        val stallTimeoutMs = SettingsManager.getSpeedtestStallTimeoutMs()
        val dlUrl = SettingsManager.getSpeedtestDownloadUrl(dlBytes)
        val ulUrl = SettingsManager.getSpeedtestUploadUrl()

        emit(detailedText = "Starting core...", simpleText = "Testing...")
        var controller: libv2ray.CoreController? = null
        try {
            currentCoroutineContext().ensureActive()
            CoreNativeManager.initCoreEnv(context)

            val rawConfig = prebuiltConfig ?: run {
                val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                if (!configResult.status || configResult.content.isBlank()) {
                    emit(detailedText = "FAILED: Invalid config", simpleText = LABEL_FAILED)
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
                .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
                .readTimeout(rwTimeoutSec, TimeUnit.SECONDS)
                .writeTimeout(rwTimeoutSec, TimeUnit.SECONDS)
                .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

            currentCoroutineContext().ensureActive()
            emit(detailedText = "Testing DL...", simpleText = "Testing...")
            val dlMbps = measureDownload(client, dlUrl, dlBytes, stallTimeoutMs)
            if (dlMbps <= 0.0) {
                emit(detailedText = "FAILED: DL Stalled/Timeout", simpleText = LABEL_FAILED)
                return null
            }

            currentCoroutineContext().ensureActive()
            val dlFormatted = String.format(java.util.Locale.US, "%.2f", dlMbps)
            emit(detailedText = "DL: $dlFormatted Mbps | Testing UL...", simpleText = "Testing...")
            val ulMbps = measureUpload(client, ulUrl, ulBytes, stallTimeoutMs)
            if (ulMbps <= 0.0) {
                emit(detailedText = "FAILED: UL Stalled", simpleText = LABEL_FAILED)
                return null
            }

            val ulFormatted = String.format(java.util.Locale.US, "%.2f", ulMbps)
            emit(
                detailedText = "DL: $dlFormatted Mbps | UL: $ulFormatted Mbps",
                simpleText = LABEL_APPROVED
            )
            return SpeedMetrics(dlMbps = dlMbps, ulMbps = ulMbps)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "RealSpeedtest failed for $guid", e)
            val msg = e.message?.take(28) ?: "Connection error"
            emit(detailedText = "FAILED: $msg", simpleText = LABEL_FAILED)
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

    private fun measureDownload(
        client: OkHttpClient,
        dlUrl: String,
        dlBytes: Long,
        stallTimeoutMs: Long
    ): Double {
        val req = Request.Builder()
            .url(dlUrl)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1.0
            val source = resp.body.source()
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
                } else if ((nowNs - lastProgressNs) / 1_000_000L > stallTimeoutMs) {
                    return -1.0
                }
            }
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            val minExpectedBytes = minOf(65536L, dlBytes / 2L).coerceAtLeast(1024L)
            if (totalRead < minExpectedBytes || elapsedSec <= 0.0) return -1.0
            return (totalRead * 8.0) / (elapsedSec * 1_000_000.0)
        }
    }

    private fun measureUpload(
        client: OkHttpClient,
        ulUrl: String,
        ulBytes: Long,
        stallTimeoutMs: Long
    ): Double {
        val chunk = ByteArray(16384) { 0x41 }
        val uploadBody = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = ulBytes
            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                var lastProgressNs = System.nanoTime()
                while (written < ulBytes) {
                    val toWrite = minOf(chunk.size.toLong(), ulBytes - written).toInt()
                    sink.write(chunk, 0, toWrite)
                    sink.flush()
                    written += toWrite
                    val nowNs = System.nanoTime()
                    if ((nowNs - lastProgressNs) / 1_000_000L > stallTimeoutMs) {
                        throw IOException("Upload stalled")
                    }
                    lastProgressNs = nowNs
                }
            }
        }

        val req = Request.Builder()
            .url(ulUrl)
            .post(uploadBody)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        val startNs = System.nanoTime()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1.0
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            if (elapsedSec <= 0.0) return -1.0
            return (ulBytes * 8.0) / (elapsedSec * 1_000_000.0)
        }
    }
}
