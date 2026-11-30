package com.leapauto.app.charge

import org.junit.Assert.assertEquals
import org.junit.Test

class ChargePriceStoreTest {

    @Test
    fun `computeCost rounds to two decimal places correctly`() {
        // 54.27 kWh * 0.60 = 32.562 -> 32.56
        assertEquals(32.56, ChargePriceStore.computeCost(54.27, 0.60), 0.001)

        // 30.5 kWh * 1.50 = 45.75 -> 45.75
        assertEquals(45.75, ChargePriceStore.computeCost(30.5, 1.50), 0.001)

        // 50.0 kWh * 1.234 = 61.7 -> 61.70
        assertEquals(61.70, ChargePriceStore.computeCost(50.0, 1.234), 0.001)

        // 边界
        assertEquals(0.0, ChargePriceStore.computeCost(0.0, 1.50), 0.001)
        assertEquals(0.0, ChargePriceStore.computeCost(54.27, 0.0), 0.001)
    }

    @Test
    fun `computePeriodCost accurately calculates weighted monthly and annual cost`() {
        // 月度场景：54.3 度，0% 快充，慢充 0.60，快充 1.50 -> 54.3 * 0.60 = 32.58
        assertEquals(32.58, ChargePriceStore.computePeriodCost(54.3, 0.0, 1.50, 0.60), 0.001)

        // 年度场景：2953.5 度，25% 快充，慢充 0.60，快充 1.50
        // 快充: 2953.5 * 0.25 = 738.375 度 * 1.50 = 1107.56
        // 慢充: 2953.5 * 0.75 = 2215.125 度 * 0.60 = 1329.08
        // 总额: 1107.56 + 1329.08 = 2436.64
        assertEquals(2436.64, ChargePriceStore.computePeriodCost(2953.5, 25.0, 1.50, 0.60), 0.001)

        // 100% 快充
        assertEquals(150.0, ChargePriceStore.computePeriodCost(100.0, 100.0, 1.50, 0.60), 0.001)

        // 边界：0 度电
        assertEquals(0.0, ChargePriceStore.computePeriodCost(0.0, 25.0, 1.50, 0.60), 0.001)
    }

    @Test
    fun `formatEnergyDisplay and formatCostDisplay format numbers gracefully`() {
        assertEquals("0", ChargePriceStore.formatEnergyDisplay(0.0))
        assertEquals("54.3", ChargePriceStore.formatEnergyDisplay(54.3))
        assertEquals("2953.5", ChargePriceStore.formatEnergyDisplay(2953.5))
        assertEquals("12850", ChargePriceStore.formatEnergyDisplay(12850.4))

        assertEquals("0", ChargePriceStore.formatCostDisplay(0.0))
        assertEquals("32.58", ChargePriceStore.formatCostDisplay(32.58))
        assertEquals("2436.6", ChargePriceStore.formatCostDisplay(2436.64))
        assertEquals("18521", ChargePriceStore.formatCostDisplay(18520.64))
    }

    @Test
    fun `charge detail item supports price and cost fields`() {
        val item = ChargeDetailItem(
            startTs = 1794668409000,
            endTs = 1794700548000,
            chargeType = "SLOW",
            energyKwh = 54.27,
            pricePerKwh = 0.60,
            costYuan = 32.56
        )

        assertEquals(0.60, item.pricePerKwh ?: 0.0, 0.001)
        assertEquals(32.56, item.costYuan ?: 0.0, 0.001)
    }

    @Test
    fun `slow price defaults to settings home price and per-record custom edit always takes precedence`() {
        // 1. 充电记录未单独设置慢充默认单价时，默认取设置中的家充单价（如 0.43）
        assertEquals(
            0.43,
            ChargePriceStore.resolveEffectiveSlowPrice(savedSlowPrice = null, settingsHomePrice = 0.43),
            0.001
        )
        // 2. 充电记录中已设置慢充默认单价（双向同步后的最新值）时，以该值为准
        assertEquals(
            0.48,
            ChargePriceStore.resolveEffectiveSlowPrice(savedSlowPrice = 0.48, settingsHomePrice = 0.43),
            0.001
        )
        // 3. 单笔慢充记录在充电记录中单独修改过单价（如 0.35）时，永远以该次修改为主，不受设置家充单价变动影响
        assertEquals(
            0.35,
            ChargePriceStore.resolveEffectivePrice(
                customPrice = 0.35,
                isFastCharge = false,
                defaultFastPrice = 1.50,
                savedSlowPrice = 0.50,
                settingsHomePrice = 0.50
            ),
            0.001
        )
        // 4. 未单独修改过的慢充记录，默认取设置中的家充单价
        assertEquals(
            0.43,
            ChargePriceStore.resolveEffectivePrice(
                customPrice = null,
                isFastCharge = false,
                defaultFastPrice = 1.50,
                savedSlowPrice = null,
                settingsHomePrice = 0.43
            ),
            0.001
        )
        // 5. 快充单价独立使用充电记录中的快充默认单价，不受家充单价影响；单笔自定义仍优先
        assertEquals(
            1.65,
            ChargePriceStore.resolveEffectivePrice(
                customPrice = null,
                isFastCharge = true,
                defaultFastPrice = 1.65,
                savedSlowPrice = 0.43,
                settingsHomePrice = 0.43
            ),
            0.001
        )
        assertEquals(
            1.28,
            ChargePriceStore.resolveEffectivePrice(
                customPrice = 1.28,
                isFastCharge = true,
                defaultFastPrice = 1.65,
                savedSlowPrice = 0.43,
                settingsHomePrice = 0.43
            ),
            0.001
        )
    }

    @Test
    fun `bidirectional sync between settings home price and charge history slow price guards recursion`() {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        val projectDir = generateSequence(java.io.File(workingDirectory)) { it.parentFile }
            .first { java.io.File(it, "app").isDirectory }
        val tripStoreSrc = java.io.File(projectDir, "app/src/main/java/com/leapauto/app/trip/TripRecordStore.kt").readText()
        val chargeStoreSrc = java.io.File(projectDir, "app/src/main/java/com/leapauto/app/charge/ChargePriceStore.kt").readText()

        org.junit.Assert.assertTrue(
            "TripRecordStore.saveElectricityPrice must sync slow default with syncHomePrice=false",
            tripStoreSrc.contains("saveDefaultSlowPrice(rounded.toDouble(), syncHomePrice = false)")
        )
        org.junit.Assert.assertTrue(
            "ChargePriceStore.saveDefaultSlowPrice must sync settings home price with syncSlowChargeDefault=false",
            chargeStoreSrc.contains("saveElectricityPrice(rounded, syncSlowChargeDefault = false)")
        )
    }
}
