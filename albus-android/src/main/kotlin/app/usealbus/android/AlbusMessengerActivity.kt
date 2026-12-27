package app.usealbus.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import app.usealbus.core.AlbusEvent
import app.usealbus.core.AlbusSubscription

/** Full-screen Activity presenting [AlbusMessengerView] for [Albus.present]. */
class AlbusMessengerActivity : AppCompatActivity() {
    private var messengerView: AlbusMessengerView? = null
    private var eventSub: AlbusSubscription? = null
    private var snapshotSub: AlbusSubscription? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initialSnapshot = Albus.controller.getSnapshot()
        if (!initialSnapshot.configured || !initialSnapshot.visible) {
            finish()
            return
        }

        val view = AlbusMessengerView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            bind(Albus.controller) { url -> Albus.openExternalUrl(this@AlbusMessengerActivity, url) }
        }
        messengerView = view
        setContentView(view)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    Albus.dismiss()
                    if (!isFinishing) finish()
                }
            },
        )

        eventSub = Albus.on { event ->
            if (event is AlbusEvent.Close) {
                runOnUiThread {
                    if (!isFinishing) finish()
                }
            }
        }
        snapshotSub = Albus.controller.subscribeSnapshot {
            if (!Albus.controller.getSnapshot().visible) {
                runOnUiThread {
                    if (!isFinishing) finish()
                }
            }
        }
    }

    override fun onDestroy() {
        eventSub?.unsubscribe()
        eventSub = null
        snapshotSub?.unsubscribe()
        snapshotSub = null
        messengerView?.destroy()
        messengerView = null
        if (isFinishing && Albus.controller.getSnapshot().visible) {
            Albus.dismiss()
        }
        super.onDestroy()
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, AlbusMessengerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
    }
}
