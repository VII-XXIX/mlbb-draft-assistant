package com.mlbb.draftassistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mlbb.draftassistant.ui.MainViewModel
import com.mlbb.draftassistant.ui.screens.DraftScreen
import com.mlbb.draftassistant.ui.screens.HeroPoolScreen
import com.mlbb.draftassistant.ui.screens.MetaScreen
import com.mlbb.draftassistant.ui.screens.SetupScreen
import com.mlbb.draftassistant.ui.theme.MlbbDraftTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MlbbDraftTheme {
                AppRoot()
            }
        }
    }
}

private enum class AppTab(val label: String) {
    DRAFT("Draft"),
    POOL("My Pool"),
    META("Meta"),
    SETUP("Overlay"),
}

@Composable
private fun AppRoot(vm: MainViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    var tab by remember { mutableStateOf(AppTab.DRAFT) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { t ->
                    val icon = when (t) {
                        AppTab.DRAFT -> Icons.Filled.SportsEsports
                        AppTab.POOL -> Icons.Filled.Star
                        AppTab.META -> Icons.Filled.Leaderboard
                        AppTab.SETUP -> Icons.Filled.Settings
                    }
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(icon, contentDescription = t.label) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (ui.loading) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            } else {
                when (tab) {
                    AppTab.DRAFT -> DraftScreen(ui, vm)
                    AppTab.POOL -> HeroPoolScreen(ui, vm)
                    AppTab.META -> MetaScreen(ui, vm)
                    AppTab.SETUP -> SetupScreen(ui, vm)
                }
            }
        }
    }
}
