package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.prefs.AppSettings
import com.example.data.prefs.ThemeMode
import com.example.ui.chat.ChatScreen
import com.example.ui.chat.ChatViewModel
import com.example.ui.memory.MemoryAndTrainingViewModel
import com.example.ui.memory.MemoryScreen
import com.example.ui.research.ResearchScreen
import com.example.ui.research.ResearchViewModel
import com.example.ui.settings.SettingsAndModelsViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.studio.StudioScreen
import com.example.ui.studio.StudioViewModel
import com.example.ui.theme.PocketPalTheme

enum class PocketPalRoute(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    CHAT("chat", "Chat", Icons.Filled.ChatBubble, Icons.Outlined.ChatBubbleOutline),
    STUDIO("studio", "Studio", Icons.Filled.Code, Icons.Outlined.Code),
    MEMORY("memory", "Memory", Icons.Filled.Memory, Icons.Outlined.Memory),
    RESEARCH("research", "Research", Icons.Filled.Public, Icons.Outlined.Public),
    SETTINGS("settings", "Settings", Icons.Filled.Settings, Icons.Outlined.Settings)
}

class PocketPalViewModelFactory(private val app: PocketPalApplication) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(ChatViewModel::class.java) -> ChatViewModel(app) as T
            modelClass.isAssignableFrom(StudioViewModel::class.java) -> StudioViewModel(app) as T
            modelClass.isAssignableFrom(MemoryAndTrainingViewModel::class.java) -> MemoryAndTrainingViewModel(app) as T
            modelClass.isAssignableFrom(ResearchViewModel::class.java) -> ResearchViewModel(app) as T
            modelClass.isAssignableFrom(SettingsAndModelsViewModel::class.java) -> SettingsAndModelsViewModel(app) as T
            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as PocketPalApplication
        val factory = PocketPalViewModelFactory(app)

        setContent {
            val settings by app.settingsStore.settingsFlow
                .collectAsStateWithLifecycle(initialValue = AppSettings())
            val useDark = when (settings.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }

            PocketPalTheme(darkTheme = useDark) {
                PocketPalRootApp(factory = factory, settings = settings)
            }
        }
    }
}

@Composable
fun PocketPalRootApp(
    factory: PocketPalViewModelFactory,
    settings: AppSettings
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: PocketPalRoute.CHAT.route

    val chatViewModel: ChatViewModel = viewModel(factory = factory)
    val studioViewModel: StudioViewModel = viewModel(factory = factory)
    val memoryViewModel: MemoryAndTrainingViewModel = viewModel(factory = factory)
    val researchViewModel: ResearchViewModel = viewModel(factory = factory)
    val settingsViewModel: SettingsAndModelsViewModel = viewModel(factory = factory)

    fun navigateTo(route: PocketPalRoute) {
        navController.navigate(route.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 680.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
            ),
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        PocketPalRoute.entries.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTo(dest) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag("nav_${dest.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        PocketPalRoute.entries.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(dest) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.label
                                    )
                                },
                                label = { Text(dest.label) },
                                modifier = Modifier.testTag("nav_${dest.route}")
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = PocketPalRoute.CHAT.route,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(PocketPalRoute.CHAT.route) {
                        ChatScreen(
                            viewModel = chatViewModel,
                            settings = settings,
                            onNavigateToModels = { navigateTo(PocketPalRoute.SETTINGS) },
                            onCreateProjectInStudio = { title, bundle ->
                                studioViewModel.createAndRunProjectFromBundle(title, bundle)
                                navigateTo(PocketPalRoute.STUDIO)
                            }
                        )
                    }
                    composable(PocketPalRoute.STUDIO.route) {
                        StudioScreen(viewModel = studioViewModel)
                    }
                    composable(PocketPalRoute.MEMORY.route) {
                        MemoryScreen(viewModel = memoryViewModel)
                    }
                    composable(PocketPalRoute.RESEARCH.route) {
                        ResearchScreen(
                            viewModel = researchViewModel,
                            settings = settings,
                            onOpenSettings = { navigateTo(PocketPalRoute.SETTINGS) }
                        )
                    }
                    composable(PocketPalRoute.SETTINGS.route) {
                        SettingsScreen(viewModel = settingsViewModel)
                    }
                }
            }
        }
    }
}
