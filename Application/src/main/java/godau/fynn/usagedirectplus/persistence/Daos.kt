package godau.fynn.usagedirectplus.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import godau.fynn.usagedirectplus.view.TextFormat
import im.dacer.androidcharts.bar.MultiValue
import im.dacer.androidcharts.bar.Value
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

abstract class BaseAppDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertApps(apps: List<StoredApp>)

    @Query("SELECT * FROM apps WHERE applicationId IN (:applicationIds)")
    protected abstract fun getAppsByApplicationIds(applicationIds: List<String>): List<StoredApp>

    protected fun resolveAppIds(applicationIds: Collection<String>): Map<String, Long> {
        val uniqueIds = LinkedHashSet(applicationIds).toList()
        if (uniqueIds.isEmpty()) return emptyMap()
        val result = HashMap<String, Long>(uniqueIds.size)
        for (chunk in uniqueIds.chunked(500)) {
            insertApps(chunk.map { StoredApp(applicationId = it) })
            for (app in getAppsByApplicationIds(chunk)) result[app.applicationId] = app.id
        }
        return result
    }
}

data class DayTotalRow(val day: Long, val total: Long)
data class AppTotalRow(val applicationId: String, val total: Long)
data class AppColorRow(val applicationId: String, val color: Int)

@Dao
abstract class UsageStatsDao : BaseAppDao() {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun insertStored(entities: Collection<StoredUsageStat>)

    @Query("SELECT COALESCE(sum(timeUsed), 0) FROM usageStats WHERE hidden = 0")
    abstract fun getTotalTimeUsed(): Long

    @Query("SELECT COALESCE(sum(timeUsed), 0) FROM usageStats WHERE day = :day AND hidden = 0")
    abstract fun getTotalTimeUsed(day: Long): Long

    @Query("SELECT count(*) FROM (SELECT DISTINCT day FROM usageStats WHERE hidden = 0)")
    abstract fun getDaysStoredAmount(): Int

    @Query("SELECT DISTINCT day FROM usageStats WHERE hidden = 0 ORDER BY day")
    abstract fun getDaysStored(): LongArray

    @Query("SELECT min(day) FROM usageStats WHERE hidden = 0")
    abstract fun getMinimumDay(): Long?

    @Query("SELECT max(day) FROM usageStats WHERE hidden = 0")
    abstract fun getMaximumDay(): Long?

    @Query("SELECT usageStats.timeUsed AS timeUsed, apps.applicationId AS applicationId, usageStats.day AS day, usageStats.hidden AS hidden FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId LEFT JOIN colors ON colors.appId = usageStats.appId WHERE usageStats.hidden = 0 ORDER BY colors.priority DESC, usageStats.timeUsed DESC")
    abstract fun getUsageStats(): Array<SimpleUsageStat>

    @Query("SELECT usageStats.day AS day, usageStats.timeUsed AS timeUsed, apps.applicationId AS applicationId, usageStats.hidden AS hidden FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId WHERE usageStats.day = :day")
    abstract fun getUsageStatsForDay(day: Long): Array<SimpleUsageStat>

    @Query("SELECT count(*) FROM usageStats WHERE hidden = 1")
    abstract fun getHiddenAmount(): Int

    @Query("UPDATE usageStats SET hidden = 0")
    abstract fun markUnhiddenAll()

    @Query("SELECT day, sum(timeUsed) AS total FROM usageStats WHERE hidden = 0 GROUP BY day ORDER BY day")
    protected abstract fun getTotalTimePerDayRows(): List<DayTotalRow>

    @Query("SELECT apps.applicationId AS applicationId, sum(usageStats.timeUsed) AS total FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId WHERE usageStats.hidden = 0 GROUP BY usageStats.appId ORDER BY sum(usageStats.timeUsed) DESC")
    protected abstract fun getTotalTimePerAppRows(): List<AppTotalRow>

    @Transaction
    open fun insert(entities: Collection<SimpleUsageStat>) {
        if (entities.isEmpty()) return
        val appIds = resolveAppIds(entities.map(SimpleUsageStat::applicationId))
        insertStored(entities.mapNotNull { s -> appIds[s.applicationId]?.let { StoredUsageStat(s.day, s.timeUsed, it, s.hidden) } })
    }

    fun getTotalTimePerDay(): Map<Long, Long> {
        val map = LinkedHashMap<Long, Long>()
        var last = Long.MAX_VALUE - 1
        for (row in getTotalTimePerDayRows()) {
            for (skipped in last + 1 until row.day) map[skipped] = 0L
            map[row.day] = row.total
            last = row.day
        }
        return map
    }

    fun getTotalTimePerApp(): Map<String, Long> =
        getTotalTimePerAppRows().associateTo(LinkedHashMap()) { it.applicationId to it.total }

    @Transaction
    open fun replaceFromIntervals(day: Long, intervals: List<UsageInterval>, zone: ZoneId = ZoneId.systemDefault()) {
        val date = LocalDate.ofEpochDay(day)
        val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val hiddenMap = getUsageStatsForDay(day).associate { it.applicationId to it.hidden }
        val timeByApp = HashMap<String, Long>()
        for (iv in intervals) {
            val dur = minOf(iv.endTime, dayEnd) - maxOf(iv.beginTime, dayStart)
            if (dur > 0L) timeByApp[iv.applicationId] = (timeByApp[iv.applicationId] ?: 0L) + dur
        }
        val stats = timeByApp.map { (pkg, time) -> SimpleUsageStat(day, time, pkg, hiddenMap[pkg] ?: false) }
        if (stats.isNotEmpty()) insert(stats)
    }

    @Transaction
    open fun markHidden(usageStat: SimpleUsageStat) {
        insert(listOf(SimpleUsageStat(usageStat.day, usageStat.timeUsed, usageStat.applicationId, true)))
    }
}

@Dao
abstract class UsageIntervalDao : BaseAppDao() {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun insertStored(intervals: List<StoredUsageInterval>)

    @Query("SELECT usageIntervals.beginTime AS beginTime, usageIntervals.endTime AS endTime, apps.applicationId AS applicationId FROM usageIntervals INNER JOIN apps ON apps.id = usageIntervals.appId WHERE usageIntervals.beginTime < :end AND usageIntervals.endTime > :start ORDER BY usageIntervals.beginTime")
    abstract fun getByTimeRange(start: Long, end: Long): List<UsageInterval>

    @Query("SELECT usageIntervals.beginTime AS beginTime, usageIntervals.endTime AS endTime, apps.applicationId AS applicationId FROM usageIntervals INNER JOIN apps ON apps.id = usageIntervals.appId WHERE apps.applicationId = :applicationId ORDER BY usageIntervals.beginTime")
    abstract fun getByApp(applicationId: String): List<UsageInterval>

    @Query("SELECT usageIntervals.beginTime AS beginTime, usageIntervals.endTime AS endTime, apps.applicationId AS applicationId FROM usageIntervals INNER JOIN apps ON apps.id = usageIntervals.appId WHERE apps.applicationId = :applicationId AND usageIntervals.beginTime < :end AND usageIntervals.endTime > :start ORDER BY usageIntervals.beginTime")
    abstract fun getByAppAndTimeRange(applicationId: String, start: Long, end: Long): List<UsageInterval>

    @Query("SELECT MAX(endTime) FROM usageIntervals")
    abstract fun getLatestEndTime(): Long?

    @Query("SELECT COUNT(*) FROM usageIntervals")
    abstract fun getCount(): Int

    @Query(
        "SELECT usageIntervals.beginTime AS beginTime, usageIntervals.endTime AS endTime, apps.applicationId AS applicationId " +
            "FROM usageIntervals INNER JOIN apps ON apps.id = usageIntervals.appId " +
            "WHERE usageIntervals.endTime > :afterEndTime " +
            "OR (usageIntervals.endTime = :afterEndTime AND usageIntervals.beginTime > :afterBeginTime) " +
            "OR (usageIntervals.endTime = :afterEndTime AND usageIntervals.beginTime = :afterBeginTime AND apps.applicationId > :afterApplicationId) " +
            "ORDER BY usageIntervals.endTime ASC, usageIntervals.beginTime ASC, apps.applicationId ASC " +
            "LIMIT :limit"
    )
    abstract fun getAfterCursor(
        afterEndTime: Long,
        afterBeginTime: Long,
        afterApplicationId: String,
        limit: Int
    ): List<UsageInterval>

    @Query("SELECT usageIntervals.beginTime AS beginTime, usageIntervals.endTime AS endTime, apps.applicationId AS applicationId FROM usageIntervals INNER JOIN apps ON apps.id = usageIntervals.appId WHERE usageIntervals.beginTime < :rangeEnd AND usageIntervals.endTime > :rangeStart")
    protected abstract fun getOverlappingInRange(rangeStart: Long, rangeEnd: Long): List<UsageInterval>

    @Transaction
    open fun insertNonOverlapping(intervals: List<UsageInterval>) {
        val valid = intervals.filter { it.endTime > it.beginTime }
        if (valid.isEmpty()) return
        val minBegin = valid.minOf { it.beginTime }
        val maxEnd = valid.maxOf { it.endTime }

        val existingByApp = HashMap<String, MutableList<UsageInterval>>()
        for (e in getOverlappingInRange(minBegin, maxEnd)) {
            existingByApp.getOrPut(e.applicationId) { mutableListOf() }.add(e)
        }
        val toInsert = ArrayList<UsageInterval>()
        for (c in valid) {
            val appList = existingByApp.getOrPut(c.applicationId) { mutableListOf() }
            if (appList.none { c.beginTime < it.endTime && c.endTime > it.beginTime }) {
                appList.add(c)
                toInsert.add(c)
            }
        }
        if (toInsert.isNotEmpty()) {
            val appIds = resolveAppIds(toInsert.map(UsageInterval::applicationId))
            insertStored(toInsert.mapNotNull { iv -> appIds[iv.applicationId]?.let { StoredUsageInterval(iv.beginTime, iv.endTime, it) } })
        }
    }
}

@Dao
abstract class AppColorDao : BaseAppDao() {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun insertStored(appColors: Array<StoredAppColor>)

    @Query("DELETE FROM colors WHERE appId = :appId")
    protected abstract fun deleteByAppId(appId: Long)

    @Query("DELETE FROM colors")
    protected abstract fun deleteAll()

    @Query("SELECT apps.applicationId AS applicationId, colors.color AS color, colors.priority AS priority FROM colors INNER JOIN apps ON apps.id = colors.appId WHERE apps.applicationId = :applicationId")
    abstract fun getAppColor(applicationId: String): AppColor?

    @Query("SELECT apps.applicationId AS applicationId, colorApps.applicationId AS color_applicationId, sum(usageStats.timeUsed) AS totalTimeUsed, colors.color AS color_color, colors.priority AS color_priority FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId LEFT JOIN colors ON usageStats.appId = colors.appId LEFT JOIN apps AS colorApps ON colorApps.id = colors.appId WHERE usageStats.hidden = 0 GROUP BY usageStats.appId ORDER BY colors.priority DESC, sum(usageStats.timeUsed) DESC")
    abstract fun getTimeAppColors(): Array<TimeAppColor>

    @Query("SELECT apps.applicationId AS applicationId, usageStats.timeUsed AS timeUsed, colors.color AS color, usageStats.day AS day, usageStats.hidden AS hidden FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId LEFT JOIN colors ON usageStats.appId = colors.appId WHERE usageStats.hidden = 0 ORDER BY usageStats.day, colors.priority DESC")
    abstract fun getColoredUsageStats(): Array<ColoredSimpleUsageStat>

    @Query("SELECT apps.applicationId AS applicationId, colors.color AS color FROM colors INNER JOIN apps ON apps.id = colors.appId")
    protected abstract fun getAppColorRows(): List<AppColorRow>

    fun getAppColorMap(): Map<String, Int> = getAppColorRows().associateTo(LinkedHashMap()) { it.applicationId to it.color }

    @Transaction
    open fun delete(appColor: AppColor) {
        resolveAppIds(listOf(appColor.applicationId))[appColor.applicationId]?.let(::deleteByAppId)
    }

    @Transaction
    open fun updateExclusive(appColors: Array<AppColor>) {
        deleteAll()
        insert(appColors)
    }

    @Transaction
    open fun insert(appColors: Array<AppColor>) {
        if (appColors.isEmpty()) return
        val appIds = resolveAppIds(appColors.map(AppColor::applicationId))
        insertStored(appColors.mapNotNull { c -> appIds[c.applicationId]?.let { StoredAppColor(it, c.color, c.priority) } }.toTypedArray())
    }
}

@Dao
abstract class LastUsedDao : BaseAppDao() {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun insertStored(lastUsedStats: Array<StoredLastUsedStat>)

    @Query("SELECT apps.applicationId AS applicationId, lastUsed.lastUsed AS lastUsed FROM lastUsed INNER JOIN apps ON apps.id = lastUsed.appId")
    abstract fun getLastUsedStats(): Array<LastUsedStat>

    @Transaction
    open fun insert(applicationLastUsedMap: Map<String, Long>) {
        if (applicationLastUsedMap.isEmpty()) return
        val existing = getLastUsedStats().associate { it.applicationId to it.lastUsed }
        val appIds = resolveAppIds(applicationLastUsedMap.keys)
        val merged = applicationLastUsedMap.entries.mapNotNull { (pkg, ts) ->
            appIds[pkg]?.let { StoredLastUsedStat(it, maxOf(existing[pkg] ?: Long.MIN_VALUE, ts)) }
        }.toTypedArray()
        if (merged.isNotEmpty()) insertStored(merged)
    }
}

@Dao
interface ScreenEventDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(events: List<ScreenEvent>)

    @Query("SELECT * FROM screenEvents WHERE timestamp >= :start AND timestamp <= :end ORDER BY timestamp, eventType")
    fun getByTimeRange(start: Long, end: Long): List<ScreenEvent>

    @Query("SELECT COUNT(*) FROM screenEvents WHERE eventType = 18 AND timestamp >= :start AND timestamp <= :end")
    fun getUnlockCount(start: Long, end: Long): Int

    @Query("SELECT * FROM screenEvents WHERE eventType IN (17, 18) AND timestamp >= :start AND timestamp <= :end ORDER BY timestamp, eventType")
    fun getKeyguardEvents(start: Long, end: Long): List<ScreenEvent>

    @Query("SELECT MIN(timestamp) FROM screenEvents")
    fun getFirstScreenEventTimestamp(): Long?

    @Query("SELECT COUNT(*) FROM screenEvents")
    fun getCount(): Int

    @Query(
        "SELECT * FROM screenEvents " +
            "WHERE timestamp > :afterTimestamp " +
            "OR (timestamp = :afterTimestamp AND eventType > :afterEventType) " +
            "ORDER BY timestamp ASC, eventType ASC " +
            "LIMIT :limit"
    )
    fun getAfterCursor(afterTimestamp: Long, afterEventType: Int, limit: Int): List<ScreenEvent>

    companion object {
        fun calculateScreenOnDuration(events: List<ScreenEvent>, windowStart: Long, windowEnd: Long): Long {
            if (windowEnd <= windowStart || events.isEmpty()) return 0L
            val screenOnly = events
                .filter { it.eventType == ScreenEvent.SCREEN_ON || it.eventType == ScreenEvent.SCREEN_OFF }
                .sortedBy { it.timestamp }
            if (screenOnly.isEmpty()) return 0L
            var total = 0L
            var onStart: Long? = null
            var seenAny = false
            for (ev in screenOnly) {
                val ts = ev.timestamp.coerceIn(windowStart, windowEnd)
                if (ev.eventType == ScreenEvent.SCREEN_ON) {
                    if (onStart == null) onStart = ts
                } else {
                    if (onStart != null) {
                        if (ts > onStart) total += (ts - onStart)
                        onStart = null
                    } else if (!seenAny && ev.timestamp >= windowStart && ts > windowStart) {
                        total += (ts - windowStart)
                    }
                }
                seenAny = true
            }
            if (onStart != null && windowEnd > onStart) total += (windowEnd - onStart)
            return total.coerceIn(0L, windowEnd - windowStart)
        }
    }
}

@Dao
abstract class WeeklyAverageDao {
    @Query("SELECT usageStats.day AS day, usageStats.timeUsed AS timeUsed, apps.applicationId AS applicationId, usageStats.hidden AS hidden FROM usageStats INNER JOIN apps ON apps.id = usageStats.appId WHERE usageStats.hidden = 0")
    protected abstract fun getUsageStats(): Array<SimpleUsageStat>

    @Query("SELECT DISTINCT apps.applicationId AS applicationId, colors.color AS color, colors.priority AS priority FROM colors INNER JOIN apps ON apps.id = colors.appId INNER JOIN usageStats ON usageStats.appId = colors.appId AND usageStats.hidden = 0 ORDER BY colors.priority DESC")
    protected abstract fun getColors(): Array<AppColor>

    @Transaction
    open fun getData(): Array<Value> {
        val usageByDay = getUsageStats().groupBy { it.day }
        val colors = getColors()
        return DayOfWeek.values().map { weekday ->
            val appSums = HashMap<String, Long>()
            var daysConsidered = 0
            for ((epochDay, stats) in usageByDay) {
                if (LocalDate.ofEpochDay(epochDay).dayOfWeek != weekday) continue
                daysConsidered++
                for (s in stats) appSums[s.applicationId] = (appSums[s.applicationId] ?: 0L) + s.timeUsed
            }
            val colorInts = arrayOfNulls<Int>(colors.size + 1)
            val avgTimes = IntArray(colors.size + 1)
            for (i in colors.indices) {
                colorInts[i] = colors[i].color
                val sum = appSums.remove(colors[i].applicationId) ?: 0L
                avgTimes[i] = if (daysConsidered > 0) (sum / 1000L / daysConsidered).toInt() else 0
            }
            colorInts[colors.size] = null
            avgTimes[colors.size] = if (daysConsidered > 0) appSums.values.sumOf { (it / 1000L / daysConsidered).toInt() } else 0
            MultiValue(avgTimes, colorInts, TextFormat.formatWeekday(weekday))
        }.toTypedArray()
    }
}
