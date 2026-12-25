package cn.ogay.wta.app

import android.app.Application

/** Process-level entry point exposing the lazily constructed [AppContainer]. */
class WtaApplication : Application() {
    val container: AppContainer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppContainer(this)
    }
}
