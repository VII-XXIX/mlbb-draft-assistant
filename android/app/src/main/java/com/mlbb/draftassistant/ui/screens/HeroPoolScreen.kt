package com.mlbb.draftassistant.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.mlbb.draftassistant.ui.theme.AccentGold
import com.mlbb.draftassistant.ui.theme.TextMuted

@Composable
fun HeroPoolScreen(ui: MainUiState, vm: MainViewModel) {
    val bundle = ui.bundle ?: return
    val mastery = ui.prefs.heroPool.mastery
    val mainLanes = ui.prefs.heroPool.mainLanes
    var query by remember { mutableStateOf("") }

    val sorted = remember(bundle, query, mastery) {
        bundle.heroList
            .filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<com.mlbb.draftassistant.core.HeroRecord> { mastery[it.id] ?: 0 }.thenBy { it.name })
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Text("My Hero Pool (${mastery.size} heroes)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("Tap 1–5★ to boost comfort picks in Solo/Ranked suggestions.", fontSize = 12.sp, color = TextMuted)

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Lane.ALL.forEach { lane ->
                FilterChip(
                    selected = lane in mainLanes,
                    onClick = { vm.toggleMainLane(lane) },
                    label = { Text(lane.shortLabel, fontSize = 11.sp) },
                )
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search heroes...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(sorted, key = { it.id }) { hero ->
                val cur = mastery[hero.id] ?: 0
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HeroBadge(hero, 34)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(hero.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text(hero.lanes.joinToString(" / ") { it.label }, fontSize = 12.sp, color = TextMuted)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            (1..5).forEach { s ->
                                Text(
                                    text = "★",
                                    fontSize = 18.sp,
                                    color = if (s <= cur) AccentGold else TextMuted.copy(alpha = 0.35f),
                                    modifier = Modifier
                                        .clickable { vm.setHeroMastery(hero.id, if (s == cur) 0 else s) }
                                        .padding(horizontal = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}
