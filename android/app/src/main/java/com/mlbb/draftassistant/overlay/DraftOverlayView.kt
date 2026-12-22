package com.mlbb.draftassistant.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mlbb.draftassistant.core.DraftReport
import com.mlbb.draftassistant.core.Lane
import com.mlbb.draftassistant.vision.LifecycleState
import com.mlbb.draftassistant.vision.PixelRect
import com.mlbb.draftassistant.vision.TrackerUpdate

/**
 * Lightweight, draggable, non-blocking TYPE_APPLICATION_OVERLAY card.
 * Appears only during the draft-pick screen and hides completely outside draft.
 */
class DraftOverlayView(
    private val context: Context,
    private val onStopRequested: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isAdded = false
    private var collapsed = false
    private var activeTab = "auto" // "auto" | "ban" | "all" | "jungle" | "gold" | "mid" | "exp" | "roam" | "tips"

    private var lastUpdate: TrackerUpdate? = null
    private var lastReport: DraftReport? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String = "#38BDF8", radiusDp: Int = 12, alpha: Int = 232): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            val rgb = Color.parseColor(fillHex)
            setColor(Color.argb(alpha, Color.red(rgb), Color.green(rgb), Color.blue(rgb)))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    fun isVisible(): Boolean = isAdded

    fun currentScreenRect(): PixelRect? {
        val v = rootView ?: return null
        if (!isAdded || v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return PixelRect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    fun render(update: TrackerUpdate, report: DraftReport) {
        lastUpdate = update
        lastReport = report
        if (!update.overlayVisible) {
            hide()
            return
        }
        ensureAdded()
        rebuildContents(update, report)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAdded() {
        if (isAdded) return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(76) // Clears top ban bar by default
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0B1120", "#283552", radiusDp = 12, alpha = 228)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        rootView = root
        layoutParams = params
        runCatching {
            windowManager.addView(root, params)
            isAdded = true
        }
    }

    fun hide() {
        val v = rootView
        if (isAdded && v != null) {
            runCatching { windowManager.removeView(v) }
        }
        isAdded = false
        rootView = null
        layoutParams = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(handle: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        handle.setOnTouchListener { _, ev ->
            val p = layoutParams ?: return@setOnTouchListener false
            val v = rootView ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = p.x; initY = p.y
                    touchX = ev.rawX; touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = initX + (ev.rawX - touchX).toInt()
                    p.y = initY + (ev.rawY - touchY).toInt()
                    runCatching { windowManager.updateViewLayout(v, p) }
                    true
                }
                else -> false
            }
        }
    }

    private fun resolveTab(update: TrackerUpdate): String = when {
        activeTab != "auto" -> activeTab
        update.lifecycleState == LifecycleState.DRAFT_BAN -> "ban"
        update.lifecycleState == LifecycleState.DRAFT_ADJUST -> "tips"
        else -> "all"
    }

    private fun rebuildContents(update: TrackerUpdate, report: DraftReport) {
        val root = rootView ?: return
        root.removeAllViews()

        if (collapsed) {
            val pill = TextView(context).apply {
                text = "MLBB • ${update.lifecycleState.name.removePrefix("DRAFT_")}"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    collapsed = false
                    lastUpdate?.let { u -> lastReport?.let { r -> rebuildContents(u, r) } }
                }
            }
            attachDrag(pill)
            root.addView(pill)
            return
        }

        val currentTab = resolveTab(update)

        // Header (drag handle + collapse + stop)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            val fmtLabel = if (update.draftFormat.bansPerTeam == 5) "10B" else "6B"
            text = "Draft Coach • $fmtLabel • ${report.patchVersion}"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val minBtn = TextView(context).apply {
            text = " — "
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setPadding(dp(8), dp(2), dp(6), dp(2))
            setOnClickListener {
                collapsed = true
                lastUpdate?.let { u -> lastReport?.let { r -> rebuildContents(u, r) } }
            }
        }
        val stopBtn = TextView(context).apply {
            text = " × "
            setTextColor(Color.parseColor("#F87171"))
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(2), dp(2), dp(2))
            setOnClickListener { onStopRequested() }
        }
        header.addView(title)
        header.addView(minBtn)
        header.addView(stopBtn)
        attachDrag(header)
        root.addView(header)

        // Detected summary + warnings
        val metaLine = TextView(context).apply {
            val unc = if (update.uncertainSlots.isNotEmpty()) " • ?${update.uncertainSlots.size}" else ""
            text = "Ally ${update.allyPicks.size} | Enemy ${update.enemyPicks.size} | Bans ${update.allyBans.size + update.enemyBans.size}$unc"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            setPadding(0, dp(2), 0, dp(4))
        }
        root.addView(metaLine)

        if (report.allyComp.warnings.isNotEmpty()) {
            val warnView = TextView(context).apply {
                text = "⚠ ${report.allyComp.warnings.first()}"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 10.5f
                setPadding(0, 0, 0, dp(4))
            }
            root.addView(warnView)
        }

        // Scrollable compact tabs
        val tabScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val tabRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val tabs = listOf(
            "ban" to "BAN",
            "all" to "ALL",
            "jungle" to "JNG",
            "gold" to "GLD",
            "mid" to "MID",
            "exp" to "EXP",
            "roam" to "ROM",
            "tips" to "TIPS",
        )
        for ((key, lbl) in tabs) {
            val selected = currentTab == key
            val tv = TextView(context).apply {
                text = lbl
                textSize = 10.5f
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(if (selected) "#062033" else "#CBD5E1"))
                background = roundedBg(
                    if (selected) "#38BDF8" else "#1A2540",
                    if (selected) "#38BDF8" else "#283552",
                    radiusDp = 6,
                    alpha = 240,
                )
                setPadding(dp(8), dp(3), dp(8), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(4) }
                setOnClickListener {
                    activeTab = key
                    lastUpdate?.let { u -> lastReport?.let { r -> rebuildContents(u, r) } }
                }
            }
            tabRow.addView(tv)
        }
        tabScroll.addView(tabRow)
        root.addView(tabScroll)

        // Body content (capped height so it never covers the whole draft screen)
        val bodyScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(276), dp(148)).apply { topMargin = dp(6) }
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        when (currentTab) {
            "ban" -> {
                for ((i, b) in report.bans.take(5).withIndex()) {
                    body.addView(rowCard(
                        "${i + 1}. ${b.heroName}",
                        "${"%.1f".format(b.score)}",
                        b.reasons.joinToString(" • ") + (if (b.warning.isNotEmpty()) " ⚠" else ""),
                        "#F87171",
                    ))
                }
            }
            "tips" -> {
                val tips = report.postLockTips
                body.addView(rowCard("Win Condition", "", tips.winCondition, "#38BDF8"))
                body.addView(rowCard("Spells", "", tips.battleSpells.joinToString(" | "), "#FBBF24"))
                for (it in tips.counterItems.take(4)) {
                    body.addView(rowCard(it.itemName, "", "${it.reason} (vs ${it.targetHeroes.joinToString(", ")})", "#4ADE80"))
                }
            }
            else -> {
                val recs = if (currentTab == "all") report.topOverall else report.picksByLane[Lane.fromCode(currentTab)].orEmpty()
                for ((i, r) in recs.take(5).withIndex()) {
                    val star = if (r.inPool) " ★" else ""
                    body.addView(rowCard(
                        "${i + 1}. ${r.heroName} (${r.lane.shortLabel})$star",
                        "${"%.1f".format(r.score)}",
                        r.reasons.joinToString(" • "),
                        "#38BDF8",
                    ))
                }
            }
        }
        bodyScroll.addView(body)
        root.addView(bodyScroll)
    }

    private fun rowCard(titleText: String, scoreText: String, subText: String, accentHex: String): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131C31", "#283552", radiusDp = 8, alpha = 235)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        val top = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val t = TextView(context).apply {
            text = titleText
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        top.addView(t)
        if (scoreText.isNotEmpty()) {
            top.addView(TextView(context).apply {
                text = scoreText
                setTextColor(Color.parseColor(accentHex))
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
            })
        }
        val sub = TextView(context).apply {
            text = subText
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10f
        }
        card.addView(top)
        card.addView(sub)
        return card
    }
}
