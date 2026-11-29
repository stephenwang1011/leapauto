package com.leapauto.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject

class WidgetStatusMapperTest {

    @Test
    fun `rounded display SOC cannot replace unknown or sub full charging SOC`() {
        val snapshot = SessionStore.WidgetSnapshot(
            vin = "fixture", carType = "C16", range = "100", soc = 100, updated = "",
            chargeState = 2, chargeRemainTime = "已充满"
        )
        assertEquals("充电已停止", WidgetStatusMapper.presentation(
            snapshot.chargeState, snapshot.chargeRemainTime, snapshot.statusLabel, snapshot.chargeSoc
        ).label)
        for (rawSoc in listOf(99.9, "未知", org.json.JSONObject.NULL, 101, "NaN")) {
            assertEquals("充电已停止", WidgetStatusMapper.presentation(
                JSONObject().put("chargeState", 2).put("soc", rawSoc).put("preciseSoc", 100)
            ).label)
        }
    }

    @Test
    fun `driving gear wins over every other widget status`() {
        assertEquals(
            "行驶中...",
            WidgetStatusMapper.label(
                mapOf(
                    "gearStatus" to "D",
                    "chargeState" to 1,
                    "driverDoorLockStatus" to true,
                    "leftFrontWindowPercent" to 30
                )
            )
        )
    }

    @Test
    fun `charging and completed states are displayed`() {
        assertEquals("充电中", WidgetStatusMapper.label(mapOf("chargeState" to 1)))
        assertEquals("充电已停止", WidgetStatusMapper.label(mapOf("chargeState" to 2)))
    }

    @Test
    fun `charging presentation overrides open window and formats remaining time`() {
        val status = JSONObject().apply {
            put("chargeState", 1)
            put("chargeRemainTime", 108)
            put("driverDoorLockStatus", true)
            put("leftFrontWindowPercent", 30)
        }

        val presentation = WidgetStatusMapper.presentation(status, "C16")

        assertEquals("剩余1时48分", presentation.label)
        assertTrue(presentation.showChargingIcon)
    }

    @Test
    fun `completed presentation remains visible until the state reports unplugged`() {
        val completed = WidgetStatusMapper.presentation(
            chargeState = 2,
            chargeRemainTime = "已充满",
            fallbackLabel = "充电完成"
        )
        val unpluggedWithOpenWindow = WidgetStatusMapper.presentation(
            chargeState = 0,
            chargeRemainTime = null,
            fallbackLabel = "车窗未关闭"
        )

        assertEquals("充电已停止", completed.label)
        assertFalse(completed.showChargingIcon)
        assertEquals("车窗未关闭", unpluggedWithOpenWindow.label)
    }

    @Test
    fun `raw and snapshot presentations share end state and SOC policy`() {
        for (state in listOf(2, 6)) {
            for (soc in listOf(null, 80, 90, 99, 100)) {
                val expected = if (soc == 100) "已充满" else "充电已停止"
                val raw = JSONObject().put("chargeState", state).put("soc", soc ?: JSONObject.NULL)
                    .put("chargeRemainTime", 0).put("leftFrontWindowPercent", 30)
                val live = WidgetStatusMapper.presentation(raw)
                val cached = WidgetStatusMapper.presentation(state, "已充满", "充电完成", soc)
                assertEquals(expected, live.label)
                assertEquals(live, cached)
                assertEquals(expected, WidgetStatusMapper.label(raw))
                assertFalse(live.showChargingIcon)
            }
        }
    }

    @Test
    fun `charging at full SOC keeps bolt and valid time or charging label`() {
        for (time in listOf(null, "0分钟", "已充满", "--", "NaN", "-1")) {
            val result = WidgetStatusMapper.presentation(1, time, "车窗未关闭", 100)
            assertEquals("充电中", result.label)
            assertTrue(result.showChargingIcon)
        }
        assertEquals("剩余45分钟", WidgetStatusMapper.presentation(1, "45分钟", null, 100).label)
        assertEquals("充电中", WidgetStatusMapper.presentation(JSONObject().put("chargeState", 1).put("soc", 100).put("chargeRemainTime", 0)).label)
    }

    @Test
    fun `scheduled waiting displays user start time and falls back when missing or malformed`() {
        // 1. Canonical HH:mm and normalized H:mm / HH:mm:ss formats (no space between time and text)
        assertEquals(
            "23:00开始充电",
            WidgetStatusMapper.presentation(4, "0分钟", null, 60, scheduledChargeStart = "23:00").label
        )
        assertEquals(
            "09:05开始充电",
            WidgetStatusMapper.presentation(4, "0分钟", null, 60, scheduledChargeStart = " 9:05 ").label
        )
        assertEquals(
            "00:30开始充电",
            WidgetStatusMapper.presentation(4, "0分钟", null, 60, scheduledChargeStart = "00:30:00").label
        )
        assertFalse(
            WidgetStatusMapper.presentation(4, "0分钟", null, 60, scheduledChargeStart = "23:00").showChargingIcon
        )

        // 2. Telemetry chargeScheduleStart takes precedence over cached scheduledChargeStart
        assertEquals(
            "22:30开始充电",
            WidgetStatusMapper.presentation(
                status = JSONObject()
                    .put("chargeState", 4)
                    .put("soc", 60)
                    .put("chargeScheduleStart", "22:30"),
                carType = "C16",
                scheduledChargeStart = "23:00"
            ).label
        )

        // 3. Blank/malformed telemetry chargeScheduleStart falls back to cached scheduledChargeStart
        for (rawTelemetry in listOf("", "null", "--", "25:00")) {
            assertEquals(
                "01:15开始充电",
                WidgetStatusMapper.presentation(
                    status = JSONObject()
                        .put("chargeState", 4)
                        .put("soc", 60)
                        .put("chargeScheduleStart", rawTelemetry),
                    carType = "C16",
                    scheduledChargeStart = "01:15"
                ).label
            )
        }

        // 4. Missing or invalid time falls back to "预约充电等待"
        for (invalid in listOf(null, "", "   ", "null", "invalid", "24:00", "23:60", "23:5", "23:00:60")) {
            assertEquals(
                "预约充电等待",
                WidgetStatusMapper.presentation(4, "0分钟", null, 60, scheduledChargeStart = invalid).label
            )
        }

        // 5. Non-scheduled states are unaffected by scheduledChargeStart
        assertEquals(
            "剩余45分钟",
            WidgetStatusMapper.presentation(1, "45分钟", null, 60, scheduledChargeStart = "23:00").label
        )
        assertEquals(
            "已充满",
            WidgetStatusMapper.presentation(2, "0分钟", null, 100, scheduledChargeStart = "23:00").label
        )
        assertEquals(
            "车窗未关闭",
            WidgetStatusMapper.presentation(0, "0分钟", "车窗未关闭", 60, scheduledChargeStart = "23:00").label
        )
        assertEquals(
            "行驶中...",
            WidgetStatusMapper.presentation(4, "0分钟", "行驶中...", 60, scheduledChargeStart = "23:00").label
        )

        // 6. Scheduled waiting status uses energy green on the 4x2 widget
        assertEquals(R.color.energy_green, ControlWidget.widgetStatusColorResource("23:00开始充电"))
        assertEquals(R.color.energy_green, ControlWidget.widgetStatusColorResource("预约充电等待"))
        assertEquals(R.color.energy_green, ControlWidget.widgetStatusColorResource("剩余45分钟 · 7.0 kW"))
        assertEquals(R.color.energy_green, ControlWidget.widgetStatusColorResource("充电中"))
        assertEquals(R.color.energy_green, ControlWidget.widgetStatusColorResource("充电完成"))
        assertEquals(R.color.driving_cyan, ControlWidget.widgetStatusColorResource("行驶中..."))
        assertEquals(R.color.alert_red, ControlWidget.widgetStatusColorResource("车窗未关闭"))
        assertEquals(R.color.widget_on_surface_variant, ControlWidget.widgetStatusColorResource("充电故障"))
    }

    @Test
    fun `schedule fault and driving priority remain and idle does not imply stopped`() {
        assertEquals("预约充电等待", WidgetStatusMapper.presentation(4, "0分钟", null, 100).label)
        assertEquals("充电故障", WidgetStatusMapper.presentation(3, "已充满", null, 100).label)
        assertNull(WidgetStatusMapper.presentation(0, "已充满", null, 100).label)
        assertEquals("车窗未关闭", WidgetStatusMapper.presentation(0, "0分钟", "车窗未关闭", 100).label)
        for (state in listOf(1, 2, 3, 4, 6)) {
            assertEquals("行驶中...", WidgetStatusMapper.presentation(state, "0分钟", "行驶中...", 100).label)
        }
    }

    @Test
    fun `locked car with an open window shows safety status`() {
        assertEquals(
            "车窗未关闭",
            WidgetStatusMapper.label(
                mapOf("driverDoorLockStatus" to true, "rightRearWindowPercent" to "15")
            )
        )
        assertEquals(
            "车窗未关闭",
            WidgetStatusMapper.label(
                mapOf("driverDoorLockStatus" to "1", "driverWindowStatus" to true)
            )
        )
    }

    @Test
    fun `open window warning does not depend on lock telemetry`() {
        assertEquals(
            "车窗未关闭",
            WidgetStatusMapper.label(
                mapOf("driverDoorLockStatus" to false, "leftFrontWindowPercent" to 30)
            )
        )
        assertEquals(
            "车窗未关闭",
            WidgetStatusMapper.label(
                mapOf("rightRearWindowPercent" to 15)
            )
        )
    }

    @Test
    fun `open window labels are ordered and T03 is excluded`() {
        val status = JSONObject().apply {
            put("rightRearWindowPercent", 15)
            put("driverWindowStatus", true)
            put("rightFrontWindowStatus", true)
        }

        assertEquals(
            listOf("左前", "右前", "右后"),
            WidgetStatusMapper.openWindowLabels(status, "C16")
        )
        assertEquals(emptyList<String>(), WidgetStatusMapper.openWindowLabels(status, "T03"))
        assertTrue(WidgetStatusMapper.hasWindowTelemetry(status, "C16"))
        assertFalse(WidgetStatusMapper.hasWindowTelemetry(status, "T03"))
        assertFalse(WidgetStatusMapper.hasWindowTelemetry(JSONObject(), "C16"))
    }

    @Test
    fun `normal unplugged parked vehicle has no widget status text`() {
        assertNull(
            WidgetStatusMapper.label(
                mapOf(
                    "chargeState" to 0,
                    "driverDoorLockStatus" to true,
                    "leftFrontWindowPercent" to 0,
                    "rightFrontWindowPercent" to 0,
                    "leftRearWindowPercent" to 0,
                    "rightRearWindowPercent" to 0
                )
            )
        )
    }

    @Test
    fun `widget refresh treats positive speed as driving regardless of door lock`() {
        assertTrue(
            WidgetStatusMapper.isDriving(
                JSONObject().apply {
                    put("speed", 12.0)
                    put("driverDoorLockStatus", true)
                }
            )
        )
        assertFalse(
            WidgetStatusMapper.isDriving(
                JSONObject().apply {
                    put("speed", 0)
                    put("driverDoorLockStatus", false)
                }
            )
        )
    }

    @Test
    fun `widget refresh treats driving gear as driving even when speed is zero`() {
        assertTrue(WidgetStatusMapper.isDriving(JSONObject().put("gearStatus", "D")))
        assertTrue(
            WidgetStatusMapper.isDriving(
                JSONObject().apply {
                    put("speed", 0)
                    put("gearStatus", "D")
                }
            )
        )
        assertFalse(
            WidgetStatusMapper.isDriving(
                JSONObject().apply {
                    put("speed", 0)
                    put("gearStatus", "P")
                }
            )
        )
    }

    @Test
    fun `driving status uses driving cyan color`() {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        val projectDir = generateSequence(java.io.File(workingDirectory)) { it.parentFile }
            .first { java.io.File(it, "app").isDirectory }

        val lightColors = java.io.File(projectDir, "app/src/main/res/values/colors.xml").readText()
        val darkColors = java.io.File(projectDir, "app/src/main/res/values-night/colors.xml").readText()
        val widgetCode = java.io.File(projectDir, "app/src/main/java/com/leapauto/app/ControlWidget.kt").readText()

        assertTrue(lightColors.contains("name=\"driving_cyan\""))
        assertTrue(darkColors.contains("name=\"driving_cyan\""))
        assertTrue(widgetCode.contains("text?.startsWith(\"行驶中\") == true -> R.color.driving_cyan"))
    }
}
