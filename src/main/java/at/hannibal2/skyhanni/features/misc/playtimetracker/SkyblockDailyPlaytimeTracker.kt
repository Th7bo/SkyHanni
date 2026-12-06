package at.hannibal2.skyhanni.features.misc.playtimetracker

import at.hannibal2.skyhanni.SkyHanniMod
import at.hannibal2.skyhanni.api.event.HandleEvent
import at.hannibal2.skyhanni.config.commands.CommandCategory
import at.hannibal2.skyhanni.config.commands.CommandRegistrationEvent
import at.hannibal2.skyhanni.config.storage.PlayerSpecificStorage.DailySkyblockPlaytimeStorage
import at.hannibal2.skyhanni.data.IslandType
import at.hannibal2.skyhanni.data.ProfileStorageData
import at.hannibal2.skyhanni.events.GuiRenderEvent
import at.hannibal2.skyhanni.events.SecondPassedEvent
import at.hannibal2.skyhanni.events.minecraft.KeyDownEvent
import at.hannibal2.skyhanni.skyhannimodule.SkyHanniModule
import at.hannibal2.skyhanni.utils.RenderUtils.renderRenderable
import at.hannibal2.skyhanni.utils.SkyBlockUtils
import at.hannibal2.skyhanni.utils.TimeUnit
import at.hannibal2.skyhanni.utils.TimeUtils.format
import at.hannibal2.skyhanni.utils.collection.CollectionUtils.addOrPut
import at.hannibal2.skyhanni.utils.compat.MinecraftCompat
import at.hannibal2.skyhanni.utils.renderables.Renderable
import at.hannibal2.skyhanni.utils.renderables.container.VerticalContainerRenderable.Companion.vertical
import at.hannibal2.skyhanni.utils.renderables.primitives.text
import com.mojang.blaze3d.platform.InputConstants
import java.time.LocalDate
import kotlin.time.Duration.Companion.seconds

@SkyHanniModule
object SkyblockDailyPlaytimeTracker {

    private val config get() = SkyHanniMod.feature.misc.dailyPlaytime

    private fun storage(): DailySkyblockPlaytimeStorage? = ProfileStorageData.playerSpecific?.skyblockDailyPlaytime

    /**
     * Average seconds per calendar day over the rolling window ending today.
     * Days with no stored row in that window are ignored (both sum and divisor), so if fewer than
     * [windowDays] days were ever recorded, the divisor is that smaller count.
     */
    fun computeRollingAverageDailySeconds(windowDays: Int): Double {
        val end = LocalDate.now()
        val span = windowDays.coerceIn(2, 90)
        val stor = storage() ?: return 0.0
        val map = stor.secondsByIsoDate
        var sum = 0L
        var recordedDays = 0
        for (i in 0 until span) {
            val iso = end.minusDays(i.toLong()).toString()
            val secs = map[iso] ?: continue
            sum += secs
            recordedDays++
        }
        if (recordedDays == 0) return 0.0
        return sum.toDouble() / recordedDays
    }

    fun secondsForCalendarDay(day: LocalDate): Long =
        storage()?.secondsByIsoDate?.get(day.toString()) ?: 0L

    /**
     * Per-island seconds of a single day, biggest first.
     * Empty for days recorded before island tracking existed.
     */
    fun islandBreakdownFor(isoDate: String): List<Pair<String, Long>> {
        val islands = storage()?.islandSecondsByIsoDate?.get(isoDate).orEmpty()
        return islands.entries
            .map { (key, secs) -> islandDisplayName(key) to secs }
            .sortedByDescending { it.second }
    }

    /** Seconds of a day that have no island attached, e.g. days partially recorded by an older version. */
    fun untrackedSecondsFor(isoDate: String): Long {
        val stor = storage() ?: return 0L
        val total = stor.secondsByIsoDate[isoDate] ?: return 0L
        val tracked = stor.islandSecondsByIsoDate[isoDate]?.values?.sum() ?: 0L
        return (total - tracked).coerceAtLeast(0L)
    }

    private fun islandDisplayName(storageKey: String): String =
        IslandType.entries.find { it.name == storageKey }?.displayName ?: storageKey

    /** Returns the all-time highest single-day playtime in seconds together with the date it was achieved. */
    fun computeAllTimeMax(): Pair<Long, LocalDate?> {
        val stor = storage() ?: return 0L to null
        val date = stor.allTimeMaxDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return stor.allTimeMaxSeconds to date
    }

    /** Short human-readable duration (hours/minutes preference). */
    fun formatSeconds(totalSeconds: Long): String =
        totalSeconds.seconds.format(biggestUnit = TimeUnit.HOUR, maxUnits = 2)

    private fun prune(stor: DailySkyblockPlaytimeStorage) {
        val retention = config.historyRetentionDays.toInt().coerceIn(14, 730)
        val today = LocalDate.now()
        val oldestKeep = today.minusDays(retention.toLong() - 1)
        val isOutdated = { key: String ->
            val d = runCatching { LocalDate.parse(key) }.getOrNull()
            d != null && d.isBefore(oldestKeep)
        }
        stor.secondsByIsoDate.keys.removeAll(isOutdated)
        stor.islandSecondsByIsoDate.keys.removeAll(isOutdated)
    }

    @HandleEvent(onlyOnSkyblock = true)
    fun onSecondPassed(event: SecondPassedEvent) {
        if (!config.enabled) return
        val stor = storage() ?: return
        val todayIso = LocalDate.now().toString()
        stor.secondsByIsoDate.addOrPut(todayIso, 1L)

        val island = SkyBlockUtils.currentIsland
        if (island.isValidIsland()) {
            stor.islandSecondsByIsoDate.getOrPut(todayIso) { mutableMapOf() }.addOrPut(island.name, 1L)
        }

        // One-time migration: initialize stored max from history for users upgrading from older versions.
        if (stor.allTimeMaxSeconds == 0L && stor.secondsByIsoDate.isNotEmpty()) {
            val best = stor.secondsByIsoDate.maxByOrNull { it.value }
            if (best != null) {
                stor.allTimeMaxSeconds = best.value
                stor.allTimeMaxDate = best.key
            }
        }

        val todayTotal = stor.secondsByIsoDate[todayIso] ?: 0L
        if (todayTotal > stor.allTimeMaxSeconds) {
            stor.allTimeMaxSeconds = todayTotal
            stor.allTimeMaxDate = todayIso
        }

        if (event.repeatSeconds(60)) {
            prune(stor)
        }
    }

    @HandleEvent(onlyOnSkyblock = true)
    fun onGuiOverlay(@Suppress("UNUSED_PARAMETER") event: GuiRenderEvent.GuiOverlayRenderEvent) {
        if (!config.enabled || !config.showOverlay) return
        val today = LocalDate.now().toString()
        val secs = storage()?.secondsByIsoDate?.get(today) ?: 0L
        val avg = computeRollingAverageDailySeconds(config.averageWindowDays.toInt().coerceIn(2, 90)).toLong()
        val window = config.averageWindowDays.toInt().coerceIn(2, 90)
        val overlayLines = buildList {
            add(Renderable.text("§eSB play today: §f${formatSeconds(secs)}"))
            add(Renderable.text("§eAvg §7(${window}d): §f${formatSeconds(avg)}"))
            if (config.showMaxPlaytime) {
                val (maxSecs, maxDate) = computeAllTimeMax()
                val dateSuffix = if (maxDate != null) " §7($maxDate)" else ""
                add(Renderable.text("§eAll-time max: §f${formatSeconds(maxSecs)}$dateSuffix"))
            }
        }
        val lines = Renderable.vertical(overlayLines, spacing = 2)
        config.overlayPosition.renderRenderable(lines, posLabel = "Daily SkyBlock playtime")
    }

    @HandleEvent
    fun onCommandRegistration(event: CommandRegistrationEvent) {
        event.registerBrigadier("shdailyplaytime") {
            description = "Opens the SkyBlock daily playtime tracker GUI with per-day history and averages."
            category = CommandCategory.USERS_ACTIVE
            simpleCallback {
                MinecraftCompat.screen = PlaytimeTrackerGui()
            }
        }
    }

    @HandleEvent
    fun onKeyDown(event: KeyDownEvent) {
        val key = config.openGuiHotkey
        if (key == InputConstants.UNKNOWN) return
        if (event.key != key) return
        if (MinecraftCompat.screen != null) return
        MinecraftCompat.screen = PlaytimeTrackerGui()
    }
}
