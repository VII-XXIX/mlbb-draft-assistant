package com.mlbb.draftassistant.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.ui.MainUiState
import com.mlbb.draftassistant.ui.MainViewModel
import com.mlbb.draftassistant.ui.theme.AccentGreen
import com.mlbb.draftassistant.ui.theme.AccentRed
import com.mlbb.draftassistant.ui.theme.TextMuted

@Composable
fun MetaScreen(ui: MainUiState, vm: MainViewModel) {
    val bundle = ui.bundle ?: return
    var laneFilter by remember { mutableStateOf<Lane?>(null) }

    val ranked = remember(bundle, ui.prefs.rankTier, laneFilter) {
        bundle.heroList
            .filter { laneFilter == null || laneFilter in it.lanes }
            .sortedByDescending {
                val st = it.statsFor(ui.prefs.rankTier)
                st.winRate * 0.65 + st.banRate * 0.35
            }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Meta & Patch ${bundle.patchVersion}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("${ui.prefs.rankTier.label} • ${bundle.heroCount} heroes • ${bundle.updatedAtIso.take(10)}", fontSize = 12.sp, color = TextMuted)
            }
            Button(onClick = { vm.triggerSyncNow() }) { Text("Sync") }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(selected = laneFilter == null, onClick = { laneFilter = null }, label = { Text("All", fontSize = 12.sp) })
            Lane.ALL.forEach { l ->
                FilterChip(selected = laneFilter == l, onClick = { laneFilter = l }, label = { Text(l.label, fontSize = 12.sp) })
            }
        }

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(ranked, key = { _, h -> h.id }) { idx, hero ->
                val st = hero.statsFor(ui.prefs.rankTier)
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${idx + 1}", fontSize = 12.sp, color = TextMuted, modifier = Modifier.width(24.dp))
                        HeroBadge(hero, 34)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(hero.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                when (hero.patchStatus) {
                                    "buff" -> Text("↑ Rising", fontSize = 11.sp, color = AccentGreen)
                                    "nerf" -> Text("↓ Falling", fontSize = 11.sp, color = AccentRed)
                                }
                            }
                            Text("${hero.roles.joinToString("/")} • ${hero.lanes.joinToString("/") { it.shortLabel }}", fontSize = 12.sp, color = TextMuted)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("WR ${"%.1f".format(st.winRate * 100)}%", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Text("Ban ${"%.0f".format(st.banRate * 100)}%", fontSize = 12.sp, color = TextMuted)
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}
