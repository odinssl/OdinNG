package go

import android.content.Context

/**
 * Compatibility stub for gomobile go.Seq when libv2ray.aar is not bundled.
 */
object Seq {
    @Volatile
    private var appContext: Context? = null

    @JvmStatic
    fun setContext(ctx: Context?) {
        appContext = ctx?.applicationContext
    }

    @JvmStatic
    fun getContext(): Context? = appContext
}
