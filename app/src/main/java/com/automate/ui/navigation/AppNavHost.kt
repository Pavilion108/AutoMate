package com.automate.ui.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.automate.ui.dashboard.DashboardScreen
import com.automate.ui.taskeditor.TaskEditorScreen
import com.automate.ui.geofencemanager.GeofenceManagerScreen
import com.automate.ui.geofencemanager.MapPickerScreen
import com.automate.ui.accounts.AccountsScreen
import com.automate.ui.settings.SettingsScreen
import com.automate.ui.setup.SetupWizardScreen
import com.automate.ui.metro.MetroTicketSettingsScreen
import com.automate.ui.regularization.RegularizationScreen

sealed class Screen(val route: String) {
    data object Dashboard : Screen("dashboard")
    data object TaskEditor : Screen("task_editor/{taskId}") {
        fun createRoute(taskId: Long = -1) = "task_editor/$taskId"
    }
    data object GeofenceManager : Screen("geofence_manager")
    data object MapPicker : Screen("map_picker")
    data object Voice : Screen("voice?auto={auto}") {
        fun createRoute(auto: Boolean = false) = "voice?auto=$auto"
    }
    data object Accounts : Screen("accounts")
    data object Settings : Screen("settings")
    data object Setup : Screen("setup")
    data object MetroTicket : Screen("metro_ticket")
    data object Regularization : Screen("regularization")
}

@Composable
fun AppNavHost(navController: NavHostController) {
    NavHost(
        navController = navController,
        startDestination = Screen.Dashboard.route
    ) {
        composable(Screen.Dashboard.route) {
            DashboardScreen(
                onNavigateToTaskEditor = { taskId ->
                    navController.navigate(Screen.TaskEditor.createRoute(taskId))
                },
                onNavigateToGeofenceManager = {
                    navController.navigate(Screen.GeofenceManager.route)
                },
                onNavigateToAccounts = {
                    navController.navigate(Screen.Accounts.route)
                },
                onNavigateToSettings = {
                    navController.navigate(Screen.Settings.route)
                },
                onNavigateToMetroTicket = {
                    navController.navigate(Screen.MetroTicket.route)
                },
                onNavigateToVoice = {
                    navController.navigate(Screen.Voice.createRoute())
                },
                onNavigateToRegularization = {
                    navController.navigate(Screen.Regularization.route)
                }
            )
        }

        composable(Screen.TaskEditor.route) { backStackEntry ->
            val taskId = backStackEntry.arguments?.getString("taskId")?.toLongOrNull() ?: -1
            TaskEditorScreen(
                taskId = taskId,
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Screen.GeofenceManager.route) {
            GeofenceManagerScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenMap = { navController.navigate(Screen.MapPicker.route) }
            )
        }

        composable(Screen.MapPicker.route) {
            MapPickerScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.Voice.route,
            arguments = listOf(
                navArgument("auto") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val auto = backStackEntry.arguments?.getBoolean("auto") ?: false
            com.automate.ui.voice.VoiceScreen(
                onNavigateBack = { navController.popBackStack() },
                autoStart = auto
            )
        }

        composable(Screen.Accounts.route) {
            AccountsScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Screen.Settings.route) {
            SettingsScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Screen.Setup.route) {
            SetupWizardScreen(
                onSetupComplete = {
                    navController.navigate(Screen.Dashboard.route) {
                        popUpTo(Screen.Setup.route) { inclusive = true }
                    }
                }
            )
        }

        composable(Screen.MetroTicket.route) {
            MetroTicketSettingsScreen(
                onNavigateBack = { navController.popBackStack() },
                onNavigateToBooking = {
                    navController.popBackStack()
                }
            )
        }

        composable(Screen.Regularization.route) {
            RegularizationScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}
