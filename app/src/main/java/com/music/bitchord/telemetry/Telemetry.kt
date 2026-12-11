package com.music.bitchord.telemetry

import android.content.Context
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.settings.AppSettings
import io.sentry.Sentry
import io.sentry.android.core.SentryAndroid

/**
 * Crash and error reporting through Sentry, opt-in and build-gated.
 *
 * Two switches, both of which have to be on: the listener's, persisted in
 * [AppSettings.crashReportsEnabled], and the build's, a DSN baked in by
 * `SENTRY_DSN`. A build without one never starts the SDK, so a fork that has
 * not configured its own project sends nothing anywhere.
 */
object Telemetry {

    @Volatile
    private var active = false

    /** Starts the SDK at launch when the listener has already opted in. */
    fun init(context: Context) {
        if (AppSettings.crashReportsEnabled.value) start(context)
    }

    /** The settings switch, applied at once rather than at the next launch. */
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled) start(context) else stop()
    }

    private fun start(context: Context) {
        if (active) return
        val dsn = BuildConfig.SENTRY_DSN
        if (dsn.isBlank()) return
        active = true
        SentryAndroid.init(context.applicationContext) { options ->
            options.dsn = dsn
            // No identifiers, no cookies, no device labels — only the crash.
            options.isSendDefaultPii = false
            options.tracesSampleRate = 0.0
        }
    }

    private fun stop() {
        if (!active) return
        active = false
        Sentry.close()
    }
}
