package io.github.smartm13.wabackup.app.ui.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.EngineState
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.DetailScaffold
import io.github.smartm13.wabackup.app.ui.screens.BackupWizardScreen
import io.github.smartm13.wabackup.app.ui.screens.ChecklistScreen
import io.github.smartm13.wabackup.app.ui.screens.ConfigScreen
import io.github.smartm13.wabackup.app.ui.screens.EngineStateCard
import io.github.smartm13.wabackup.app.ui.screens.HomeScreen
import io.github.smartm13.wabackup.app.ui.screens.JobDetailScreen
import io.github.smartm13.wabackup.app.ui.screens.JobsScreen
import io.github.smartm13.wabackup.app.ui.screens.RestoreWizardScreen

object Routes {
    const val HOME: String = "home"
    const val JOBS: String = "jobs"
    const val CONFIG: String = "config"
    const val BACKUP: String = "backup"
    const val RESTORE: String = "restore"

    private const val JOB = "job"
    private const val CHECKLIST = "checklist"
    internal const val ARG_JOB_ID = "jobId"
    internal const val JOB_PATTERN = "$JOB/{$ARG_JOB_ID}"
    internal const val CHECKLIST_PATTERN = "$CHECKLIST?$ARG_JOB_ID={$ARG_JOB_ID}"

    /** Routes that an intent may open. */
    val LINKABLE: Set<String> = setOf(HOME, JOBS, CONFIG, CHECKLIST)

    fun job(jobId: String): String = "$JOB/${Uri.encode(jobId)}"

    /** Progress is kept per restore job; `null` opens a general checklist. */
    fun checklist(jobId: String? = null): String =
        if (jobId == null) CHECKLIST else "$CHECKLIST?$ARG_JOB_ID=${Uri.encode(jobId)}"
}

private enum class Tab(val route: String, val label: String, val icon: ImageVector) {
    HOME(Routes.HOME, "Home", Icons.Outlined.Home),
    JOBS(Routes.JOBS, "Jobs", Icons.Outlined.SwapVert),
    CONFIG(Routes.CONFIG, "Config", Icons.Outlined.Settings),
}

@Composable
fun AppNavHost(graph: AppGraph, requestedRoute: String?, onRouteOpened: () -> Unit) {
    val nav = rememberNavController()
    val currentRoute = nav.currentBackStackEntryAsState().value?.destination?.route

    LaunchedEffect(requestedRoute) {
        if (requestedRoute == null) return@LaunchedEffect
        if (Tab.entries.any { it.route == requestedRoute }) {
            nav.openTab(requestedRoute)
        } else {
            nav.navigate(requestedRoute) { launchSingleTop = true }
        }
        onRouteOpened()
    }

    Scaffold(
        bottomBar = {
            if (Tab.entries.any { it.route == currentRoute }) {
                NavigationBar {
                    Tab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = tab.route == currentRoute,
                            onClick = { nav.openTab(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets(0), // Each screen has its own top bar and insets.
    ) { padding ->
        NavHost(nav, startDestination = Routes.HOME, Modifier.padding(padding).consumeWindowInsets(padding)) {
            composable(Routes.HOME) {
                HomeScreen(
                    graph = graph,
                    onBackup = { nav.navigate(Routes.BACKUP) },
                    onRestore = { nav.navigate(Routes.RESTORE) },
                    onOpenJob = { nav.navigate(Routes.job(it)) },
                    onOpenConfig = { nav.openTab(Routes.CONFIG) },
                    onOpenChecklist = { nav.navigate(Routes.checklist()) },
                )
            }
            composable(Routes.JOBS) {
                WithSession(graph, "Jobs", onBack = { nav.openTab(Routes.HOME) }) { session ->
                    JobsScreen(graph, session, onOpenJob = { nav.navigate(Routes.job(it)) })
                }
            }
            composable(Routes.CONFIG) {
                WithSession(graph, "Config", onBack = { nav.openTab(Routes.HOME) }) { session ->
                    ConfigScreen(graph, session)
                }
            }
            composable(Routes.BACKUP) {
                WithSession(graph, "Back up this phone", onBack = nav::popBackStack) { session ->
                    BackupWizardScreen(
                        graph = graph,
                        session = session,
                        onClose = { nav.popBackStack() },
                        onOpenConfig = { nav.openTab(Routes.CONFIG) },
                        onStarted = nav::replaceWithJob,
                    )
                }
            }
            composable(Routes.RESTORE) {
                WithSession(graph, "Restore on this phone", onBack = nav::popBackStack) { session ->
                    RestoreWizardScreen(
                        graph = graph,
                        session = session,
                        onClose = { nav.popBackStack() },
                        onOpenConfig = { nav.openTab(Routes.CONFIG) },
                        onOpenChecklist = { nav.navigate(Routes.checklist()) },
                        onStarted = nav::replaceWithJob,
                    )
                }
            }
            composable(
                Routes.JOB_PATTERN,
                arguments = listOf(navArgument(Routes.ARG_JOB_ID) { type = NavType.StringType }),
            ) { entry ->
                val jobId = entry.arguments?.getString(Routes.ARG_JOB_ID).orEmpty()
                WithSession(graph, "Transfer", onBack = nav::popBackStack) { session ->
                    JobDetailScreen(
                        graph = graph,
                        session = session,
                        jobId = jobId,
                        onBack = { nav.popBackStack() },
                        onOpenChecklist = { nav.navigate(Routes.checklist(jobId)) },
                    )
                }
            }
            composable(
                Routes.CHECKLIST_PATTERN,
                arguments = listOf(
                    navArgument(Routes.ARG_JOB_ID) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                WithSession(graph, "Offline restore checklist", onBack = nav::popBackStack) { session ->
                    ChecklistScreen(
                        graph = graph,
                        session = session,
                        jobId = entry.arguments?.getString(Routes.ARG_JOB_ID),
                        onBack = { nav.popBackStack() },
                        onOpenJob = { nav.navigate(Routes.job(it)) },
                    )
                }
            }
        }
    }

    NotificationPermissionPrompt(graph)
    TransferMessageDialogs(graph)
}

/** Shows how to unlock the app instead of [content] while storage access is missing. */
@Composable
private fun WithSession(
    graph: AppGraph,
    title: String,
    onBack: () -> Unit,
    content: @Composable (EngineSession) -> Unit,
) {
    val state by graph.engine.collectAsStateWithLifecycle()
    when (val current = state) {
        is EngineState.Ready -> content(current.session)
        else -> DetailScaffold(title, onBack = onBack) { EngineStateCard(graph, current) }
    }
}

/** Asks once a transfer runs, when it is clear what the notifications are for. */
@SuppressLint("InlinedApi") // Only launched when needsNotificationPermission() is true, i.e. on API 33+.
@Composable
private fun NotificationPermissionPrompt(graph: AppGraph) {
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(service.running) {
        if (service.running && !asked && graph.permissions.needsNotificationPermission()) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun TransferMessageDialogs(graph: AppGraph) {
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    service.warning?.let { MessageDialog("Check your files", it, onDismiss = graph.transfers::clearWarning) }
    service.error?.let { MessageDialog("Transfer not running", it, onDismiss = graph.transfers::clearError) }
}

@Composable
private fun MessageDialog(title: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

private fun NavHostController.openTab(route: String) = navigate(route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

/** Back from a new job leads to Home, not into the finished wizard. */
private fun NavHostController.replaceWithJob(jobId: String) = navigate(Routes.job(jobId)) {
    popUpTo(graph.findStartDestination().id)
}
