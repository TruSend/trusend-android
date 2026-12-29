package ai.trusend.example

import ai.trusend.sdk.LogLevel
import ai.trusend.sdk.TruSend
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TruSend.logLevel = LogLevel.INFO
        TruSend.configure(this, appId = getString(R.string.trusend_app_id))
    }
}

class MainActivity : Activity() {
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        fun button(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { action() }
            layout.addView(this, LinearLayout.LayoutParams(-2, -2))
        }
        val chat = button("Open chat") { TruSend.present(this) }
        scope.launch { TruSend.unreadCount.collect { chat.text = if (it == 0) "Open chat" else "Open chat ($it)" } }
        button("Allow storage") { TruSend.setConsent(true) }
        button("Sign out") { TruSend.logout() }
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        TruSend.setScreen("Main")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
