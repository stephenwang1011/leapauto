package com.leapauto.app.charge

import android.content.Context
import android.content.SharedPreferences
import com.leapauto.app.trip.TripRecordStore
import java.util.Locale
import kotlin.math.roundToInt

class ChargePriceStore(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /**
     * 读取慢充（家充）默认单价：
     * - 未在充电记录中单独配置过时，默认取「设置 → 电池电费配置 → 家充单价」；
     * - 设置页与充电记录「默认单价」修改后均会双向同步。
     */
    fun loadDefaultSlowPrice(): Double {
        val savedSlow = if (prefs.contains(KEY_DEFAULT_SLOW_PRICE)) {
            roundTwoDecimals(prefs.getFloat(KEY_DEFAULT_SLOW_PRICE, 0f).toDouble()).takeIf { it > 0.0 }
        } else {
            null
        }
        val settingsHomePrice = TripRecordStore(appContext).loadElectricityPrice()
        return resolveEffectiveSlowPrice(savedSlowPrice = savedSlow, settingsHomePrice = settingsHomePrice)
    }

    /** 保存慢充（家充）默认单价，默认同步回写至设置中的家充单价（不影响已单独修改过的单笔充电记录）。 */
    fun saveDefaultSlowPrice(price: Double, syncHomePrice: Boolean = true) {
        if (price <= 0.0) return
        val rounded = roundTwoDecimals(price.coerceIn(0.1, 5.0))
        prefs.edit().putFloat(KEY_DEFAULT_SLOW_PRICE, rounded.toFloat()).apply()
        if (syncHomePrice) {
            TripRecordStore(appContext).saveElectricityPrice(rounded, syncSlowChargeDefault = false)
        }
    }

    fun loadDefaultFastPrice(): Double {
        val raw = prefs.getFloat(KEY_DEFAULT_FAST_PRICE, DEFAULT_FAST_PRICE.toFloat()).toDouble()
        return roundTwoDecimals(raw).takeIf { it > 0.0 } ?: DEFAULT_FAST_PRICE
    }

    fun saveDefaultFastPrice(price: Double) {
        if (price <= 0.0) return
        val rounded = roundTwoDecimals(price.coerceIn(0.1, 10.0))
        prefs.edit().putFloat(KEY_DEFAULT_FAST_PRICE, rounded.toFloat()).apply()
    }

    fun loadCustomPrice(startTs: Long): Double? {
        if (startTs <= 0L) return null
        val key = "$PREFIX_CUSTOM_PRICE$startTs"
        return if (prefs.contains(key)) {
            roundTwoDecimals(prefs.getFloat(key, 0f).toDouble()).takeIf { it > 0.0 }
        } else {
            null
        }
    }

    fun saveCustomPrice(startTs: Long, price: Double) {
        if (startTs <= 0L || price <= 0.0) return
        val rounded = roundTwoDecimals(price)
        val key = "$PREFIX_CUSTOM_PRICE$startTs"
        prefs.edit().putFloat(key, rounded.toFloat()).apply()
    }

    fun resolvePrice(startTs: Long, isFastCharge: Boolean): Double {
        val savedSlow = if (prefs.contains(KEY_DEFAULT_SLOW_PRICE)) {
            roundTwoDecimals(prefs.getFloat(KEY_DEFAULT_SLOW_PRICE, 0f).toDouble()).takeIf { it > 0.0 }
        } else {
            null
        }
        return resolveEffectivePrice(
            customPrice = loadCustomPrice(startTs),
            isFastCharge = isFastCharge,
            defaultFastPrice = loadDefaultFastPrice(),
            savedSlowPrice = savedSlow,
            settingsHomePrice = TripRecordStore(appContext).loadElectricityPrice()
        )
    }

    companion object {
        private const val PREF_NAME = "charge_price_store"
        private const val KEY_DEFAULT_SLOW_PRICE = "default_slow_price"
        private const val KEY_DEFAULT_FAST_PRICE = "default_fast_price"
        private const val PREFIX_CUSTOM_PRICE = "custom_price_"
        const val DEFAULT_FAST_PRICE = 1.50

        private fun roundTwoDecimals(value: Double): Double =
            String.format(Locale.US, "%.2f", value).toDoubleOrNull() ?: value

        /** 慢充默认单价：充电记录未单独设置时默认取设置里的家充单价。 */
        fun resolveEffectiveSlowPrice(
            savedSlowPrice: Double?,
            settingsHomePrice: Double
        ): Double {
            if (savedSlowPrice != null && savedSlowPrice > 0.0) return roundTwoDecimals(savedSlowPrice)
            return if (settingsHomePrice > 0.0) roundTwoDecimals(settingsHomePrice) else TripRecordStore.DEFAULT_ELECTRICITY_PRICE
        }

        /**
         * 单笔充电记录的有效单价解析优先级：
         * 1. 该笔记录在充电记录中单独修改过的单价（始终以这次修改为主）；
         * 2. 快充使用充电记录独立维护的快充默认单价；
         * 3. 慢充使用与设置双向同步的慢充/家充默认单价（未设置时默认取设置中的家充单价）。
         */
        fun resolveEffectivePrice(
            customPrice: Double?,
            isFastCharge: Boolean,
            defaultFastPrice: Double,
            savedSlowPrice: Double?,
            settingsHomePrice: Double
        ): Double {
            if (customPrice != null && customPrice > 0.0) return roundTwoDecimals(customPrice)
            return if (isFastCharge) {
                roundTwoDecimals(defaultFastPrice.takeIf { it > 0.0 } ?: DEFAULT_FAST_PRICE)
            } else {
                resolveEffectiveSlowPrice(savedSlowPrice = savedSlowPrice, settingsHomePrice = settingsHomePrice)
            }
        }

        fun computeCost(energyKwh: Double, pricePerKwh: Double): Double {
            if (energyKwh <= 0.0 || pricePerKwh <= 0.0) return 0.0
            val total = energyKwh * pricePerKwh
            return (total * 100.0).roundToInt() / 100.0
        }

        fun computePeriodCost(
            totalEnergyKwh: Double,
            fastChargePercent: Double,
            fastPrice: Double,
            slowPrice: Double
        ): Double {
            if (totalEnergyKwh <= 0.0) return 0.0
            val clampedPercent = fastChargePercent.coerceIn(0.0, 100.0)
            val fastEnergy = totalEnergyKwh * (clampedPercent / 100.0)
            val slowEnergy = maxOf(0.0, totalEnergyKwh - fastEnergy)
            val fastCost = computeCost(fastEnergy, fastPrice)
            val slowCost = computeCost(slowEnergy, slowPrice)
            return ((fastCost + slowCost) * 100.0).roundToInt() / 100.0
        }

        fun formatEnergyDisplay(energyKwh: Double): String {
            if (energyKwh <= 0.0) return "0"
            return if (energyKwh >= 10_000.0) {
                String.format(java.util.Locale.US, "%.0f", energyKwh)
            } else {
                String.format(java.util.Locale.US, "%.1f", energyKwh)
            }
        }

        fun formatCostDisplay(costYuan: Double): String {
            if (costYuan <= 0.0) return "0"
            return when {
                costYuan >= 10_000.0 -> String.format(java.util.Locale.US, "%.0f", costYuan)
                costYuan >= 1_000.0 -> String.format(java.util.Locale.US, "%.1f", costYuan)
                else -> String.format(java.util.Locale.US, "%.2f", costYuan)
            }
        }
    }
}
