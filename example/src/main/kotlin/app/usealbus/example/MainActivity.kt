package app.usealbus.example

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import app.usealbus.android.Albus
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusEvent
import app.usealbus.core.AlbusPresentOptions
import app.usealbus.core.AlbusSubscription
import app.usealbus.core.AlbusTheme
import app.usealbus.core.AlbusView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Sample Android Activity demonstrating Albus SDK configuration, conversation presentation,
 * deep-linking, server-signed customer identification, logout, live unread badges, and push tap handling.
 */
class MainActivity : AppCompatActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var unreadSub: AlbusSubscription? = null
    private var eventSub: AlbusSubscription? = null

    private lateinit var unreadBadgeText: TextView
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        unreadBadgeText = findViewById(R.id.unreadBadgeText)
        statusText = findViewById(R.id.statusText)
        val conversationInput = findViewById<EditText>(R.id.conversationIdInput)
        val ssoTokenInput = findViewById<EditText>(R.id.ssoTokenInput)

        // Replace with your real Albus / Quills instance URL and workspace slug.
        Albus.configure(
            context = applicationContext,
            configuration = AlbusConfiguration(
                instanceUrl = "https://support.example.com",
                workspace = "acme",
                theme = AlbusTheme.AUTO,
                debug = true,
            ),
        )

        updateUnreadBadge(0)
        unreadSub = Albus.onUnreadCountChange { count ->
            runOnUiThread { updateUnreadBadge(count) }
        }
        eventSub = Albus.on { event ->
            runOnUiThread {
                when (event) {
                    is AlbusEvent.Identify -> {
                        statusText.text = if (event.success) {
                            "Identified: ${event.user?.email ?: "customer"}"
                        } else {
                            "Identify failed: ${event.error ?: "unknown"}"
                        }
                    }
                    is AlbusEvent.Error -> {
                        statusText.text = "Error [${event.error.code}]: ${event.error.message}"
                    }
                    else -> Unit
                }
            }
        }

        findViewById<Button>(R.id.openMessengerButton).setOnClickListener {
            Albus.present(this, AlbusPresentOptions(view = AlbusView.MESSAGES))
        }

        findViewById<Button>(R.id.deepLinkButton).setOnClickListener {
            val conversationId = conversationInput.text.toString().trim().ifEmpty { null }
            Albus.present(
                this,
                AlbusPresentOptions(
                    view = AlbusView.MESSAGES,
                    conversationId = conversationId,
                ),
            )
        }

        // SECURITY: Always fetch ssoToken from your own backend server. Never embed your widget
        // secret or sign JWTs inside your Android APK.
        findViewById<Button>(R.id.identifyButton).setOnClickListener {
            val ssoToken = ssoTokenInput.text.toString().trim()
            uiScope.launch {
                val result = Albus.identify(ssoToken)
                statusText.text = if (result.success) {
                    "Identified ${result.user?.name ?: result.user?.email}"
                } else {
                    "Identify failed: ${result.error}"
                }
            }
        }

        findViewById<Button>(R.id.logoutButton).setOnClickListener {
            uiScope.launch {
                Albus.logout()
                statusText.text = "Logged out and cleared local session"
            }
        }

        findViewById<Button>(R.id.refreshUnreadButton).setOnClickListener {
            uiScope.launch {
                val count = Albus.getUnreadCount()
                updateUnreadBadge(count)
            }
        }

        handlePushIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePushIntent(intent)
    }

    override fun onDestroy() {
        unreadSub?.unsubscribe()
        eventSub?.unsubscribe()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun updateUnreadBadge(count: Int) {
        unreadBadgeText.text = getString(R.string.unread_label, count)
    }

    private fun handlePushIntent(intent: Intent?) {
        val extras = intent?.extras ?: return
        if (!Albus.isAlbusPush(extras)) return
        uiScope.launch {
            Albus.handlePush(extras, this@MainActivity)
        }
    }
}
