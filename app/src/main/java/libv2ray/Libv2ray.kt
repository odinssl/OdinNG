package libv2ray

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Compatibility stubs for libv2ray (AndroidLibXrayLite) when the native AAR is not bundled.
 */
interface CoreCallbackHandler {
    fun startup(): Long
    fun shutdown(): Long
    fun onEmitStatus(l: Long, s: String?): Long
}

interface ProcessFinder {
    fun findProcessByConnection(
        network: String,
        srcIP: String,
        srcPort: Long,
        destIP: String,
        destPort: Long
    ): Long
}

class CoreController(private val handler: CoreCallbackHandler?) {
    private val running = AtomicBoolean(false)
    private var processFinder: ProcessFinder? = null

    val isRunning: Boolean
        get() = running.get()

    fun registerProcessFinder(finder: ProcessFinder?) {
        processFinder = finder
    }

    fun startLoop(configContent: String?, tunFd: Int) {
        if (configContent.isNullOrBlank()) {
            throw IllegalArgumentException("Empty V2Ray configuration")
        }
        running.set(true)
        handler?.startup()
        handler?.onEmitStatus(0L, "Core stub started")
    }

    fun stopLoop() {
        if (running.compareAndSet(true, false)) {
            handler?.shutdown()
            handler?.onEmitStatus(0L, "Core stub stopped")
        }
    }

    fun queryAllOutboundTrafficStats(): String = ""

    fun measureDelay(url: String?): Long = -1L
}

object Libv2ray {
    @JvmStatic
    fun initCoreEnv(assetPath: String?, deviceId: String?) {
        // No-op in compatibility stub
    }

    @JvmStatic
    fun reconcileBrowserDialer(dialerAddr: String?) {
        // No-op in compatibility stub
    }

    @JvmStatic
    fun checkVersionX(): String = "Xray-core (stub)"

    @JvmStatic
    fun measureOutboundDelay(config: String?, testUrl: String?): Long = -1L

    @JvmStatic
    fun newCoreController(handler: CoreCallbackHandler?): CoreController {
        return CoreController(handler)
    }

    @JvmStatic
    fun fetchQuicCertSha256(requestJson: String?): String {
        return """{"error":"Native libv2ray core not bundled"}"""
    }

    @JvmStatic
    fun fetchTlsCertSha256(requestJson: String?): String {
        return """{"error":"Native libv2ray core not bundled"}"""
    }
}
