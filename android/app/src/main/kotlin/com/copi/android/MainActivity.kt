package com.copi.android

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.copi.sync.Endpoint
import com.copi.sync.EndpointError
import com.copi.sync.EndpointResult

/**
 * The whole UI: the server address, a Start/Stop button and the live status. Nothing here can be driven
 * from another app (no intent extras are read), and the status shown is [SyncHub]'s, so reopening the
 * screen while the service runs shows the real state.
 */
class MainActivity : Activity() {
    private val statusListener = SyncHub.Listener { status ->
        statusText.text = StatusText.screen(this, status)
        toggleButton.setText(if (status.running) R.string.button_stop else R.string.button_start)
    }

    private lateinit var serverInput: EditText
    private lateinit var toggleButton: Button
    private lateinit var statusText: TextView
    private lateinit var notificationsHint: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        serverInput = findViewById(R.id.server_input)
        toggleButton = findViewById(R.id.toggle_button)
        statusText = findViewById(R.id.status_text)
        notificationsHint = findViewById(R.id.notifications_hint)

        applyInsets(findViewById(R.id.root))
        serverInput.setText(Settings.server(this))
        serverInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                serverInput.error = null
            }
        })
        toggleButton.setOnClickListener {
            if (SyncHub.status.running) SyncService.stop(this) else onStartClicked()
        }
    }

    override fun onStart() {
        super.onStart()
        SyncHub.addListener(statusListener) // also delivers the current status right away
        notificationsHint.visibility = if (notificationsBlocked()) View.VISIBLE else View.GONE
    }

    override fun onStop() {
        SyncHub.removeListener(statusListener)
        super.onStop()
    }

    private fun onStartClicked() {
        val parsed = Endpoint.parse(serverInput.text.toString())
        if (parsed is EndpointResult.Invalid) {
            serverInput.error = getString(errorMessage(parsed.error))
            return
        }
        Settings.saveServer(this, serverInput.text.toString().trim())
        SyncHub.update { it.copy(failure = null, imagesIgnored = 0) }
        if (notificationsBlocked()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            launchService()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        // Denied or not, the foreground service still runs; the hint explains the missing notification.
        notificationsHint.visibility = if (notificationsBlocked()) View.VISIBLE else View.GONE
        launchService()
    }

    private fun launchService() {
        try {
            SyncService.start(this)
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: not expected from a visible Activity, but never crash on it.
            SyncHub.update { it.copy(failure = SyncHub.Failure.START_NOT_ALLOWED) }
        }
    }

    private fun notificationsBlocked(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    private fun errorMessage(error: EndpointError): Int = when (error) {
        EndpointError.EMPTY -> R.string.error_empty
        EndpointError.CONTAINS_WHITESPACE -> R.string.error_whitespace
        EndpointError.MISSING_HOST -> R.string.error_missing_host
        EndpointError.INVALID_HOST -> R.string.error_invalid_host
        EndpointError.IPV6_NEEDS_BRACKETS -> R.string.error_ipv6_brackets
        EndpointError.INVALID_PORT -> R.string.error_invalid_port
        EndpointError.PORT_OUT_OF_RANGE -> R.string.error_port_range
    }

    /** Targeting Android 15+ draws edge to edge: keep the content clear of the system bars. */
    private fun applyInsets(root: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return // not edge to edge before Android 15 anyway
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
    }
}
