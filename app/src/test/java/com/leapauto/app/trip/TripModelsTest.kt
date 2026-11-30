// [FEATURE: TRIP_LOG] - 行程模型与路线展示单元测试
package com.leapauto.app.trip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TripModelsTest {

    private val tz = TimeZone.getTimeZone("GMT+8")

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long {
        return Calendar.getInstance(tz).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun sampleTrip(
        startLocation: String?,
        endLocation: String?,
        distanceKm: Double = 43.0,
        id: String = "test-1",
        endTimeEpochMs: Long = 1700003600000L,
        costYuan: Double = 2.71
    ): TripRecord {
        return TripRecord(
            id = id,
            vin = "LFZ63AZ55SH023503",
            startTimeEpochMs = endTimeEpochMs - 3600_000L,
            endTimeEpochMs = endTimeEpochMs,
            startMileage = 10000.0,
            endMileage = 10000.0 + distanceKm,
            distanceKm = distanceKm,
            startSoc = 80.0,
            endSoc = 70.0,
            consumedKwh = 6.3,
            avgKwhPer100Km = 14.7,
            estimatedCostYuan = costYuan,
            startLocation = startLocation,
            endLocation = endLocation
        )
    }

    @Test
    fun `routeDisplayPair preserves both departure and destination even when locations are identical`() {
        val trip = sampleTrip("吾悦华府A区", "吾悦华府A区", distanceKm = 43.0)
        val route = trip.routeDisplayPair()
        assertEquals(Pair("吾悦华府A区", "吾悦华府A区"), route)
    }

    @Test
    fun `routeDisplayPair presents distinct start and end locations`() {
        val trip = sampleTrip("吾悦华府A区", "江汉路步行街", distanceKm = 25.0)
        val route = trip.routeDisplayPair()
        assertEquals(Pair("吾悦华府A区", "江汉路步行街"), route)
    }

    @Test
    fun `routeDisplayPair falls back gracefully when only start location is known`() {
        val trip = sampleTrip("吾悦华府A区", null, distanceKm = 10.0)
        val route = trip.routeDisplayPair()
        assertEquals(Pair("吾悦华府A区", "目的地"), route)
    }

    @Test
    fun `routeDisplayPair falls back gracefully when only end location is known`() {
        val trip = sampleTrip(null, "吾悦华府A区", distanceKm = 10.0)
        val route = trip.routeDisplayPair()
        assertEquals(Pair("起始地", "吾悦华府A区"), route)
    }

    @Test
    fun `routeDisplayPair returns null when both locations are null or blank`() {
        val tripNull = sampleTrip(null, null, distanceKm = 5.0)
        assertNull(tripNull.routeDisplayPair())

        val tripBlank = sampleTrip("   ", "", distanceKm = 5.0)
        assertNull(tripBlank.routeDisplayPair())
    }

    @Test
    fun `groupByMonthAndDay clusters trips by month and day and expands only today by default`() {
        val nowMs = epoch(2026, 11, 30, 18, 0)
        val todayAfternoon = sampleTrip("公司", "家", distanceKm = 12.5, id = "t-today-2", endTimeEpochMs = epoch(2026, 11, 30, 17, 30), costYuan = 1.20)
        val todayMorning = sampleTrip("家", "公司", distanceKm = 12.0, id = "t-today-1", endTimeEpochMs = epoch(2026, 11, 30, 8, 45), costYuan = 1.10)
        val yesterdayTrip = sampleTrip("停车场", "商场", distanceKm = 9.0, id = "t-yest", endTimeEpochMs = epoch(2026, 11, 29, 16, 40), costYuan = 0.47)
        val earlierNovTrip = sampleTrip("A", "B", distanceKm = 20.0, id = "t-nov20", endTimeEpochMs = epoch(2026, 11, 20, 13, 56), costYuan = 1.25)
        val lastYearTrip = sampleTrip("旧起点", "旧终点", distanceKm = 30.0, id = "t-2025", endTimeEpochMs = epoch(2025, 12, 31, 20, 0), costYuan = 3.00)

        // 刻意打乱输入顺序，验证按时间倒序归类
        val groups = TripHistoryGrouping.groupByMonthAndDay(
            records = listOf(yesterdayTrip, lastYearTrip, todayMorning, earlierNovTrip, todayAfternoon),
            nowEpochMs = nowMs,
            timeZone = tz
        )

        assertEquals(2, groups.size)
        val novGroup = groups[0]
        assertEquals("2026年11月", novGroup.monthKey)
        assertEquals("11月", novGroup.title)
        assertEquals(4, novGroup.tripCount)
        assertEquals(53.5, novGroup.totalDistanceKm, 0.01)
        assertEquals(4.02, novGroup.totalCostYuan, 0.01)
        assertEquals(3, novGroup.days.size)

        // 11月30日（今天）
        val day30 = novGroup.days[0]
        assertEquals("2026-11-30", day30.dayKey)
        assertEquals("今天 · 11月30日", day30.label)
        assertEquals(listOf("t-today-2", "t-today-1"), day30.trips.map { it.id })
        assertEquals(24.5, day30.totalDistanceKm, 0.01)
        assertEquals(2.30, day30.totalCostYuan, 0.01)

        // 11月29日（昨天）
        val day29 = novGroup.days[1]
        assertEquals("2026-11-29", day29.dayKey)
        assertEquals("昨天 · 11月29日", day29.label)
        assertEquals(1, day29.trips.size)

        // 11月20日（历史日期）
        val day20 = novGroup.days[2]
        assertEquals("2026-11-20", day20.dayKey)
        assertEquals("11月20日", day20.label)

        // 跨年月份显示完整年份
        val dec2025 = groups[1]
        assertEquals("2025年12月", dec2025.monthKey)
        assertEquals("2025年12月", dec2025.title)
        assertEquals("12月31日", dec2025.days.single().label)

        // 默认展开当月，且日期层仅展开当天（今天）
        assertEquals(setOf("2026年11月"), TripHistoryGrouping.defaultExpandedMonths(groups, nowMs, tz))
        assertEquals(setOf("2026-11-30"), TripHistoryGrouping.defaultExpandedDays(groups, nowMs, tz))
    }

    @Test
    fun `defaultExpandedDays collapses all days when there are no trips today and handles year-boundary yesterday`() {
        val newYearDay = epoch(2026, 1, 1, 10, 0)
        val newYearEveTrip = sampleTrip("跨年起点", "家", distanceKm = 15.0, id = "t-eve", endTimeEpochMs = epoch(2025, 12, 31, 23, 30), costYuan = 1.50)

        val groups = TripHistoryGrouping.groupByMonthAndDay(
            records = listOf(newYearEveTrip),
            nowEpochMs = newYearDay,
            timeZone = tz
        )

        assertEquals(1, groups.size)
        assertEquals("昨天 · 12月31日", groups.single().days.single().label)
        // 今天无行程时，月份仍展开最近月份以便查看日期列表，但所有日期默认收纳折叠
        assertEquals(setOf("2025年12月"), TripHistoryGrouping.defaultExpandedMonths(groups, newYearDay, tz))
        assertTrue("今天无行程时，所有日期应默认收纳", TripHistoryGrouping.defaultExpandedDays(groups, newYearDay, tz).isEmpty())
    }
}
