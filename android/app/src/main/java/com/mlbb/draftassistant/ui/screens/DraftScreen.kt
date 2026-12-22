package com.mlbb.draftassistant.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.mlbb.draftassistant.core.BanRecommendation
import com.mlbb.draftassistant.core.DraftFormat
import com.mlbb.draftassistant.core.HeroRecord
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.core.PickRecommendation
import com.mlbb.draftassistant.core.QueueType
import com.mlbb.draftassistant.core.RankTier
import com.mlbb.draftassistant.ui.InputMode
import com.mlbb.draftassistant.ui.MainUiState
import com.mlbb.draftassistant.ui.MainViewModel
import com.mlbb.draftassistant.ui.theme.AccentBlue
import com.mlbb.draftassistant.ui.theme.AccentGold
import com.mlbb.draftassistant.ui.theme.AccentRed
import com.mlbb.draftassistant.ui.theme.BorderSlate
import com.mlbb.draftassistant.ui.theme.TextMuted
import com.mlbb.draftassistant.ui.theme.roleColor

@Composable
fun HeroBadge(hero: HeroRecord, sizeDp: Int = 34) {
    val c = roleColor(hero.roles.firstOrNull())
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(c.copy(alpha = 0.2f))
            .border(1.dp, c.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = hero.initials, color = c, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DraftScreen(ui: MainUiState, vm: MainViewModel) {
    val bundle = ui.bundle ?: return
    val report = ui.report ?: return
    val draft = ui.draftState
    var selectedTab by remember { mutableStateOf("all") }
    var showPicker by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Draft Bench • Patch ${bundle.patchVersion}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("Phase: ${report.phase.uppercase()} • ${ui.prefs.rankTier.label} ${ui.prefs.queueType.label}", fontSize = 12.sp, color = TextMuted)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { vm.resetDraft() }) { Text("Reset") }
                    Button(onClick = { showPicker = true }) { Text("+ Hero") }
                }
            }
        }

        // Rank / Format / Pool-Only controls
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RankTier.entries.filter { it != RankTier.ALL }.forEach { r ->
                    FilterChip(
                        selected = ui.prefs.rankTier == r,
                        onClick = { vm.updateRank(r) },
                        label = { Text(r.label, fontSize = 12.sp) },
                    )
                }
                DraftFormat.entries.forEach { f ->
                    FilterChip(
                        selected = ui.prefs.draftFormat == f,
                        onClick = { vm.updateFormat(f) },
                        label = { Text(f.label, fontSize = 12.sp) },
                    )
                }
                FilterChip(
                    selected = ui.prefs.poolOnly,
                    onClick = { vm.togglePoolOnly() },
                    label = { Text("My Pool Only", fontSize = 12.sp) },
                )
            }
        }

        // Compact draft summary board
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bans (tap to remove)", fontSize = 12.sp, color = TextMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        draft.allyBans.forEach { id ->
                            bundle.heroesById[id]?.let { h ->
                                ChipBadge("B: ${h.name} ×", AccentBlue) { vm.removeAllyBan(id) }
                            }
                        }
                        draft.enemyBans.forEach { id ->
                            bundle.heroesById[id]?.let { h ->
                                ChipBadge("E: ${h.name} ×", AccentRed) { vm.removeEnemyBan(id) }
                            }
                        }
                        if (draft.allyBans.isEmpty() && draft.enemyBans.isEmpty()) {
                            Text("No bans yet", fontSize = 12.sp, color = TextMuted)
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Ally (${report.allyComp.physicalCount}P/${report.allyComp.magicCount}M)", fontSize = 12.sp, color = AccentBlue, fontWeight = FontWeight.SemiBold)
                            draft.allyPicks.forEach { p ->
                                bundle.heroesById[p.heroId]?.let { h ->
                                    ChipBadge("${h.name} ×", AccentBlue) { vm.removeAllyPick(p.heroId) }
                                }
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Enemy (${report.enemyComp.physicalCount}P/${report.enemyComp.magicCount}M)", fontSize = 12.sp, color = AccentRed, fontWeight = FontWeight.SemiBold)
                            draft.enemyPicks.forEach { p ->
                                bundle.heroesById[p.heroId]?.let { h ->
                                    ChipBadge("${h.name} ×", AccentRed) { vm.removeEnemyPick(p.heroId) }
                                }
                            }
                        }
                    }
                    if (report.allyComp.warnings.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            report.allyComp.warnings.forEach { w ->
                                Text("⚠ $w", fontSize = 12.sp, color = AccentGold)
                            }
                        }
                    }
                }
            }
        }

        // Recommendation tabs
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val tabs = listOf("ban" to "BAN", "all" to "ALL", "jungle" to "HYPER", "gold" to "GOLD", "mid" to "MID", "exp" to "EXP", "roam" to "ROAM", "tips" to "TIPS")
                tabs.forEach { (key, lbl) ->
                    FilterChip(
                        selected = selectedTab == key,
                        onClick = { selectedTab = key },
                        label = { Text(lbl, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                    )
                }
            }
        }

        when (selectedTab) {
            "ban" -> items(report.bans, key = { "b_${it.heroId}" }) { b ->
                bundle.heroesById[b.heroId]?.let { hero ->
                    BanRowCard(hero, b) { vm.applyHero(b.heroId, InputMode.ALLY_BAN) }
                }
            }
            "tips" -> item {
                val tips = report.postLockTips
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Win Condition", fontWeight = FontWeight.Bold, color = AccentBlue, fontSize = 13.sp)
                        Text(tips.winCondition, fontSize = 13.sp)
                        Text("Battle Spells", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            tips.battleSpells.forEach { s -> ChipBadge(s, AccentGold) {} }
                        }
                        Text("Emblem", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(tips.emblemTip, fontSize = 12.sp, color = TextMuted)
                        Text("Priority Counter Items", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        tips.counterItems.forEach { it ->
                            Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                Text(it.itemName, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text("${it.reason} • vs ${it.targetHeroes.joinToString(", ")}", fontSize = 12.sp, color = TextMuted)
                            }
                        }
                    }
                }
            }
            else -> {
                val list = if (selectedTab == "all") report.topOverall else report.picksByLane[Lane.fromCode(selectedTab)].orEmpty()
                items(list, key = { "p_${selectedTab}_${it.heroId}" }) { rec ->
                    bundle.heroesById[rec.heroId]?.let { hero ->
                        PickRowCard(hero, rec) { vm.applyHero(rec.heroId, InputMode.ALLY_PICK) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showPicker) {
        HeroPickerDialog(
            heroes = bundle.heroList,
            mode = ui.inputMode,
            onModeChange = { vm.setInputMode(it) },
            onSelect = { id ->
                vm.applyHero(id)
                showPicker = false
            },
            onDismiss = { showPicker = false },
        )
    }
}

@Composable
private fun ChipBadge(text: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = tint.copy(alpha = 0.14f),
        modifier = Modifier
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
    ) {
        Text(text, color = tint, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BanRowCard(hero: HeroRecord, b: BanRecommendation, onBan: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HeroBadge(hero, 38)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("${b.heroName}  •  ${"%.1f".format(b.score)}", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    b.reasons.forEach { Text(it, fontSize = 12.sp, color = TextMuted) }
                }
                if (b.warning.isNotEmpty()) Text("⚠ ${b.warning}", fontSize = 12.sp, color = AccentGold)
            }
            OutlinedButton(
                onClick = onBan,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentRed),
            ) { Text("Ban", fontSize = 12.sp) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickRowCard(hero: HeroRecord, rec: PickRecommendation, onPick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HeroBadge(hero, 38)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(rec.heroName, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(rec.lane.shortLabel, fontSize = 12.sp, color = AccentBlue)
                    if (rec.inPool) Text("★".repeat(rec.mastery.coerceIn(1, 5)), fontSize = 11.sp, color = AccentGold)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    rec.reasons.forEach { Text(it, fontSize = 12.sp, color = TextMuted) }
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("${"%.1f".format(rec.score)}", fontWeight = FontWeight.Bold, color = AccentBlue, fontSize = 13.sp)
                OutlinedButton(onClick = onPick) { Text("Pick", fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun HeroPickerDialog(
    heroes: List<HeroRecord>,
    mode: InputMode,
    onModeChange: (InputMode) -> Unit,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, heroes) {
        if (query.isBlank()) heroes else heroes.filter { it.name.contains(query, ignoreCase = true) }
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth().height(520.dp),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Add Hero to Draft", fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    InputMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = { onModeChange(m) },
                            label = { Text(m.label, fontSize = 11.sp) },
                        )
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search hero...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(filtered, key = { it.id }) { h ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, BorderSlate, RoundedCornerShape(8.dp))
                                .clickable { onSelect(h.id) }
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HeroBadge(h, 30)
                            Spacer(Modifier.width(8.dp))
                            Text(h.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(h.lanes.joinToString("/") { it.shortLabel }, fontSize = 12.sp, color = TextMuted)
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
            }
        }
    }
}
