package io.github.smartm13.wabackup.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.navigation.AppNavHost
import io.github.smartm13.wabackup.app.ui.navigation.Routes
import io.github.smartm13.wabackup.app.ui.theme.WaBackupTheme

class MainActivity : ComponentActivity() {
    private val graph: AppGraph get() = (application as WaBackupApp).graph

    /** A destination requested by a notification, until the navigation host has opened it. */
    private val requestedRoute = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // After a rotation the back stack is restored, so the old request must not be repeated.
        if (savedInstanceState == null) requestedRoute.value = routeFrom(intent)
        setContent {
            WaBackupTheme {
                AppNavHost(
                    graph = graph,
                    requestedRoute = requestedRoute.value,
                    onRouteOpened = { requestedRoute.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeFrom(intent)?.let { requestedRoute.value = it }
    }

    override fun onStart() {
        super.onStart()
        graph.transfers.appVisible = true
    }

    override fun onResume() {
        super.onResume()
        graph.refresh() // The user may be returning from the All Files Access settings.
    }

    override fun onStop() {
        graph.transfers.appVisible = false
        super.onStop()
    }

    /** Any app can send these extras, so they may only open screens, never start anything. */
    private fun routeFrom(intent: Intent): String? {
        val jobId = intent.getStringExtra(EXTRA_JOB_ID)
        if (!jobId.isNullOrEmpty()) return Routes.job(jobId)
        return intent.getStringExtra(EXTRA_OPEN_ROUTE)?.takeIf { it in Routes.LINKABLE }
    }

    companion object {
        /** Opens the detail screen of this job. */
        const val EXTRA_JOB_ID: String = "io.github.smartm13.wabackup.extra.JOB_ID"

        /** Opens one of [Routes.LINKABLE]. */
        const val EXTRA_OPEN_ROUTE: String = "io.github.smartm13.wabackup.extra.OPEN_ROUTE"
    }
}
