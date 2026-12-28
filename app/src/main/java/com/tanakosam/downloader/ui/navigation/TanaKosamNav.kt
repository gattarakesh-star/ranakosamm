package com.tanakosam.downloader.ui.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tanakosam.downloader.ui.home.HomeScreen
import com.tanakosam.downloader.ui.details.DetailsScreen
import com.tanakosam.downloader.ui.screens.DownloadsScreen
import com.tanakosam.downloader.ui.history.HistoryScreen
import com.tanakosam.downloader.ui.settings.SettingsScreen

object Routes {
    const val HOME = "home"
    const val DETAILS = "details?url={url}"
    const val DOWNLOADS = "downloads"
    const val HISTORY = "history"
    const val SETTINGS = "settings"

    fun details(url: String) = "details?url=${android.net.Uri.encode(url)}"
}

@Composable
fun TanaKosamNav() {
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(
                onAnalyze = { url -> navController.navigate(Routes.details(url)) },
                onOpenDownloads = { navController.navigate(Routes.DOWNLOADS) },
                onOpenHistory = { navController.navigate(Routes.HISTORY) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) }
            )
        }
        composable(
            route = Routes.DETAILS,
            arguments = listOf(navArgument("url") { type = NavType.StringType; defaultValue = "" })
        ) { backStack ->
            val url = android.net.Uri.decode(backStack.arguments?.getString("url").orEmpty())
            DetailsScreen(
                url = url,
                onBack = { navController.popBackStack() },
                onOpenDownloads = { navController.navigate(Routes.DOWNLOADS) }
            )
        }
        composable(Routes.DOWNLOADS) {
            DownloadsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.HISTORY) {
            HistoryScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(onBack = { navController.popBackStack() })
        }
    }
}
