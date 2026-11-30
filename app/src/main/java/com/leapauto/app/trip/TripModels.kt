// [FEATURE: TRIP_LOG] - 行程与能耗记账核心数据模型
package com.leapauto.app.trip

import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

enum class TripType {
    DRIVING,            // 行车行驶
    STATIONARY_AC       // 原地驻车空调
}

data class TripRecord(
    val id: String,
    val vin: String,
    val startTimeEpochMs: Long,
    val endTimeEpochMs: Long,
    val startMileage: Double,
    val endMileage: Double,
    val distanceKm: Double,
    val startSoc: Double,
    val endSoc: Double,
    val consumedKwh: Double,
    val avgKwhPer100Km: Double,
    val estimatedCostYuan: Double,
    val fuelConsumedLiters: Double? = null,
    val startLocation: String? = null,
    val endLocation: String? = null,
    val type: TripType = TripType.DRIVING,
    val chargedDuringTrip: Boolean = false,
    val startTimeReliable: Boolean = true
) {
    /**
     * 判断当前行程卡片是否应当降级为仅展示到达时间（如“今天 · 16:40 到达”），
     * 避免在漏捕出发时刻时把上一段停车时间错当成出发时间并算出极低的异常均速。
     */
    fun shouldDegradeToArrivalOnly(): Boolean {
        if (!startTimeReliable) return true
        val durationMs = endTimeEpochMs - startTimeEpochMs
        if (durationMs <= 0L) return true
        return TripReconciliationEngine.isImplausibleParkingSpan(distanceKm, durationMs)
    }

    /** 获取格式化的出发地与目的地配对（即使起终点相同也完整呈现，避免吞掉目的地） */
    fun routeDisplayPair(): Pair<String, String>? {
        val start = startLocation?.trim()?.takeIf { it.isNotBlank() }
        val end = endLocation?.trim()?.takeIf { it.isNotBlank() }
        if (start == null && end == null) return null
        return Pair(start ?: "起始地", end ?: "目的地")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("vin", vin)
        put("startTimeEpochMs", startTimeEpochMs)
        put("endTimeEpochMs", endTimeEpochMs)
        put("startMileage", startMileage)
        put("endMileage", endMileage)
        put("distanceKm", distanceKm)
        put("startSoc", startSoc)
        put("endSoc", endSoc)
        put("consumedKwh", consumedKwh)
        put("avgKwhPer100Km", avgKwhPer100Km)
        put("estimatedCostYuan", estimatedCostYuan)
        fuelConsumedLiters?.let { put("fuelConsumedLiters", it) }
        startLocation?.let { put("startLocation", it) }
        endLocation?.let { put("endLocation", it) }
        put("type", type.name)
        put("chargedDuringTrip", chargedDuringTrip)
        put("startTimeReliable", startTimeReliable)
    }

    companion object {
        fun fromJson(json: JSONObject): TripRecord? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val vin = json.optString("vin").takeIf { it.isNotBlank() } ?: return null
            val startMs = json.optLong("startTimeEpochMs", 0L)
            val endMs = json.optLong("endTimeEpochMs", 0L)
            val distance = json.optDouble("distanceKm", 0.0)
            val startSoc = json.optDouble("startSoc", 0.0)
            val endSoc = json.optDouble("endSoc", 0.0)
            val consumedKwh = json.optDouble("consumedKwh", 0.0)
            val avgKwh = json.optDouble("avgKwhPer100Km", 0.0)
            val cost = json.optDouble("estimatedCostYuan", 0.0)
            val fuel = if (json.has("fuelConsumedLiters")) json.optDouble("fuelConsumedLiters") else null
            val startLoc = json.optString("startLocation").takeIf { it.isNotBlank() }
            val endLoc = json.optString("endLocation").takeIf { it.isNotBlank() }
            val typeStr = json.optString("type", TripType.DRIVING.name)
            val type = runCatching { TripType.valueOf(typeStr) }.getOrDefault(TripType.DRIVING)
            val charged = json.optBoolean("chargedDuringTrip", false)
            val startReliable = json.optBoolean("startTimeReliable", true)
            val startMil = json.optDouble("startMileage", 0.0)
            val endMil = json.optDouble("endMileage", startMil + distance)

            return TripRecord(
                id = id,
                vin = vin,
                startTimeEpochMs = startMs,
                endTimeEpochMs = endMs,
                startMileage = startMil,
                endMileage = endMil,
                distanceKm = distance,
                startSoc = startSoc,
                endSoc = endSoc,
                consumedKwh = consumedKwh,
                avgKwhPer100Km = avgKwh,
                estimatedCostYuan = cost,
                fuelConsumedLiters = fuel,
                startLocation = startLoc,
                endLocation = endLoc,
                type = type,
                chargedDuringTrip = charged,
                startTimeReliable = startReliable
            )
        }
    }
}

/** 驻车检查点：用于纯遥测差分对账 */
data class TripCheckpoint(
    val vin: String,
    val timestampEpochMs: Long,
    val mileage: Double,
    val soc: Double,
    val isDriving: Boolean,
    val gear: String? = null,
    val locationName: String? = null,
    val fuelSoc: Double? = null,
    val departureEpochMs: Long? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("vin", vin)
        put("timestampEpochMs", timestampEpochMs)
        put("mileage", mileage)
        put("soc", soc)
        put("isDriving", isDriving)
        gear?.let { put("gear", it) }
        locationName?.let { put("locationName", it) }
        fuelSoc?.let { put("fuelSoc", it) }
        departureEpochMs?.let { put("departureEpochMs", it) }
    }

    companion object {
        fun fromJson(json: JSONObject): TripCheckpoint? {
            val vin = json.optString("vin").takeIf { it.isNotBlank() } ?: return null
            val ts = json.optLong("timestampEpochMs", 0L)
            val mileage = json.optDouble("mileage", -1.0)
            if (mileage < 0) return null
            val soc = json.optDouble("soc", -1.0)
            if (soc < 0) return null
            val driving = json.optBoolean("isDriving", false)
            val gear = json.optString("gear").takeIf { it.isNotBlank() }
            val loc = json.optString("locationName").takeIf { it.isNotBlank() }
            val fuelSoc = if (json.has("fuelSoc")) json.optDouble("fuelSoc") else null
            val departureMs = if (json.has("departureEpochMs")) {
                json.optLong("departureEpochMs", 0L).takeIf { it > 0L }
            } else null

            return TripCheckpoint(
                vin = vin,
                timestampEpochMs = ts,
                mileage = mileage,
                soc = soc,
                isDriving = driving,
                gear = gear,
                locationName = loc,
                fuelSoc = fuelSoc,
                departureEpochMs = departureMs
            )
        }
    }
}

data class TripSummary(
    val totalDistanceKm: Double,
    val totalKwh: Double,
    val avgKwhPer100Km: Double,
    val totalCostYuan: Double,
    val tripCount: Int,
    val totalFuelLiters: Double = 0.0
)

/** 行驶记录按自然日归类的二级分组模型 */
data class TripDayGroup(
    val dayKey: String,
    val label: String,
    val trips: List<TripRecord>,
    val totalDistanceKm: Double,
    val totalCostYuan: Double
)

/** 行驶记录按月份归类的一级分组模型（内含每日子分组） */
data class TripMonthGroup(
    val monthKey: String,
    val title: String,
    val days: List<TripDayGroup>,
    val tripCount: Int,
    val totalDistanceKm: Double,
    val totalCostYuan: Double
)

/** 行驶记录「月份 ➔ 每日日期」二级归类与默认展开策略（纯函数，便于单测验证） */
object TripHistoryGrouping {

    fun monthKeyOf(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        return String.format(
            Locale.US,
            "%04d年%02d月",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1
        )
    }

    fun dayKeyOf(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun groupByMonthAndDay(
        records: List<TripRecord>,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): List<TripMonthGroup> {
        if (records.isEmpty()) return emptyList()

        val nowCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowEpochMs }
        val currentYearPrefix = String.format(Locale.US, "%04d年", nowCal.get(Calendar.YEAR))
        val todayKey = dayKeyOf(nowEpochMs, timeZone)
        val yesterdayCal = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val yesterdayKey = dayKeyOf(yesterdayCal.timeInMillis, timeZone)

        val sorted = records.sortedByDescending { it.endTimeEpochMs }
        val monthMap = linkedMapOf<String, LinkedHashMap<String, MutableList<TripRecord>>>()
        sorted.forEach { record ->
            val mKey = monthKeyOf(record.endTimeEpochMs, timeZone)
            val dKey = dayKeyOf(record.endTimeEpochMs, timeZone)
            monthMap.getOrPut(mKey) { linkedMapOf() }
                .getOrPut(dKey) { mutableListOf() }
                .add(record)
        }

        return monthMap.map { (monthKey, dayMap) ->
            val dayGroups = dayMap.map { (dayKey, dayTrips) ->
                val sampleCal = Calendar.getInstance(timeZone).apply {
                    timeInMillis = dayTrips.first().endTimeEpochMs
                }
                val datePart = String.format(
                    Locale.US,
                    "%02d月%02d日",
                    sampleCal.get(Calendar.MONTH) + 1,
                    sampleCal.get(Calendar.DAY_OF_MONTH)
                )
                val label = when (dayKey) {
                    todayKey -> "今天 · $datePart"
                    yesterdayKey -> "昨天 · $datePart"
                    else -> datePart
                }
                TripDayGroup(
                    dayKey = dayKey,
                    label = label,
                    trips = dayTrips,
                    totalDistanceKm = dayTrips.sumOf { it.distanceKm },
                    totalCostYuan = dayTrips.sumOf { it.estimatedCostYuan }
                )
            }
            val title = if (monthKey.startsWith(currentYearPrefix)) {
                monthKey.substringAfter("年")
            } else {
                monthKey
            }
            TripMonthGroup(
                monthKey = monthKey,
                title = title,
                days = dayGroups,
                tripCount = dayGroups.sumOf { it.trips.size },
                totalDistanceKm = dayGroups.sumOf { it.totalDistanceKm },
                totalCostYuan = dayGroups.sumOf { it.totalCostYuan }
            )
        }
    }

    fun defaultExpandedMonths(
        groups: List<TripMonthGroup>,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Set<String> {
        if (groups.isEmpty()) return emptySet()
        val currentMonthKey = monthKeyOf(nowEpochMs, timeZone)
        return when {
            groups.any { it.monthKey == currentMonthKey } -> setOf(currentMonthKey)
            else -> setOf(groups.first().monthKey)
        }
    }

    /** 每日分组默认收纳折叠，仅当存在「今天」的行程时默认展开当天分组。 */
    fun defaultExpandedDays(
        groups: List<TripMonthGroup>,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Set<String> {
        if (groups.isEmpty()) return emptySet()
        val todayKey = dayKeyOf(nowEpochMs, timeZone)
        val hasToday = groups.any { month -> month.days.any { it.dayKey == todayKey } }
        return if (hasToday) setOf(todayKey) else emptySet()
    }
}
