package app.usealbus.example

import android.app.Application
import app.usealbus.android.Albus
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusTheme

/**
 * Configures [Albus] once at process start so Activity recreations do not reset SDK state and
 * background [ExampleFirebaseMessagingService] callbacks already have an initialized SDK.
 */
class ExampleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Replace with your real Albus / Quills instance URL and workspace slug.
        Albus.configure(
            context = this,
            configuration = AlbusConfiguration(
                instanceUrl = "https://support.example.com",
                workspace = "acme",
                theme = AlbusTheme.AUTO,
                debug = true,
            ),
        )
    }
}
