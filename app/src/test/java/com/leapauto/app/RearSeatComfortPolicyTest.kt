package com.leapauto.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RearSeatComfortPolicyTest {

    @Test
    fun `layer 1 parseValidSeatLevel accepts 0 to 3 and rejects invalid sentinels`() {
        assertEquals(0, RearSeatComfortPolicy.parseValidSeatLevel(0))
        assertEquals(1, RearSeatComfortPolicy.parseValidSeatLevel("1"))
        assertEquals(2, RearSeatComfortPolicy.parseValidSeatLevel(" 2 "))
        assertEquals(3, RearSeatComfortPolicy.parseValidSeatLevel(3))

        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(null))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(JSONObject.NULL))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(""))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel("--"))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(-1))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(4))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(7))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(15))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(255))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel("255"))
        assertNull(RearSeatComfortPolicy.parseValidSeatLevel(1.5))
    }

    @Test
    fun `layer 2 excludes compact T03 while keeping C11 C16 C10 C01 B10 signal-driven`() {
        assertTrue(RearSeatComfortPolicy.isModelExcludedFromRearSeats("T03"))
        assertTrue(RearSeatComfortPolicy.isModelExcludedFromRearSeats("零跑 T03"))
        assertTrue(RearSeatComfortPolicy.isModelExcludedFromRearSeats("t03 403舒享版"))
        assertFalse(RearSeatComfortPolicy.supportsRearSeats("T03"))

        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("C11"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("C11 增程 300智享版"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("C16"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("C10"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("C01"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats("B10"))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats(null))
        assertFalse(RearSeatComfortPolicy.isModelExcludedFromRearSeats(""))
        assertTrue(RearSeatComfortPolicy.supportsRearSeats("C11"))
        assertTrue(RearSeatComfortPolicy.supportsRearSeats("C16"))
    }

    @Test
    fun `layer 3 resolveRearSeatLevel enforces exclusion sentinel suppression learned-unsupported and active self-heal`() {
        // C11 with valid signal 0 shows normally when not learned unsupported
        assertEquals(0, RearSeatComfortPolicy.resolveRearSeatLevel("C11", 0, learnedUnsupported = false))
        assertEquals(2, RearSeatComfortPolicy.resolveRearSeatLevel("C11", "2", learnedUnsupported = false))

        // C11 with missing or CAN invalid sentinel returns null
        assertNull(RearSeatComfortPolicy.resolveRearSeatLevel("C11", null, learnedUnsupported = false))
        assertNull(RearSeatComfortPolicy.resolveRearSeatLevel("C11", 255, learnedUnsupported = false))

        // T03 is always excluded even if firmware reports 0 or 1
        assertNull(RearSeatComfortPolicy.resolveRearSeatLevel("T03", 0, learnedUnsupported = false))
        assertNull(RearSeatComfortPolicy.resolveRearSeatLevel("零跑 T03", 1, learnedUnsupported = false))

        // Learned unsupported suppresses static 0, but active 1..3 self-heals
        assertNull(RearSeatComfortPolicy.resolveRearSeatLevel("C11", 0, learnedUnsupported = true))
        assertEquals(2, RearSeatComfortPolicy.resolveRearSeatLevel("C11", 2, learnedUnsupported = true))
    }

    @Test
    fun `layer 3 classifies unsupported control errors without false positives on transient or auth errors`() {
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("该车型不支持此功能"))
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("车辆未配备后排座椅通风"))
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("车辆未配置该能力"))
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("无此功能"))
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("Feature not supported"))
        assertTrue(RearSeatComfortPolicy.isUnsupportedControlError("控车失败(10500): 该车型不支持此功能"))

        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("操作密码错误，请重试"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("token失效，不支持继续访问"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("请求超时，请重试"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("网络连接异常"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("车联服务繁忙，请稍后再试"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("共享账号不支持该功能"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("子账号不支持远程控制"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("行车中不支持远程控制"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("低电量不支持开启"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("当前挡位不支持操作"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("OTA升级期间不支持操作"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("车辆休眠中不支持"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError("HTTP 503"))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError(null))
        assertFalse(RearSeatComfortPolicy.isUnsupportedControlError(""))
    }

    @Test
    fun `layer 3 maps rear heating and ventilation commands independently and layer 4 sanitizes plans and labels`() {
        assertEquals(RearSeatComfortFeature.HEATING, RearSeatComfortPolicy.featureForCommand("leftRearSeatHeating_2"))
        assertEquals(RearSeatComfortFeature.HEATING, RearSeatComfortPolicy.featureForCommand("rightRearSeatHeating_0"))
        assertEquals(RearSeatComfortFeature.HEATING, RearSeatComfortPolicy.featureForCommand("二排左加热2档"))
        assertEquals(RearSeatComfortFeature.VENTILATION, RearSeatComfortPolicy.featureForCommand("leftRearSeatVentilation_2"))
        assertEquals(RearSeatComfortFeature.VENTILATION, RearSeatComfortPolicy.featureForCommand("rightRearSeatVentilation_0"))
        assertEquals(RearSeatComfortFeature.VENTILATION, RearSeatComfortPolicy.featureForCommand("二排右通风2档"))
        assertNull(RearSeatComfortPolicy.featureForCommand("driverSeatHeating_2"))
        assertNull(RearSeatComfortPolicy.featureForCommand("passengerSeatVentilation_2"))

        val fullPlan = ScheduledAcPlan(
            enabled = true,
            driverHeating = true,
            leftRearHeating = true,
            leftRearVent = true,
            rightRearHeating = true,
            rightRearVent = true
        )
        val t03Sanitized = RearSeatComfortPolicy.sanitizeScheduledPlan(fullPlan, "T03", false, false)
        assertTrue(t03Sanitized.driverHeating)
        assertFalse(t03Sanitized.leftRearHeating)
        assertFalse(t03Sanitized.leftRearVent)
        assertFalse(t03Sanitized.rightRearHeating)
        assertFalse(t03Sanitized.rightRearVent)

        val c11HeatOnly = RearSeatComfortPolicy.sanitizeScheduledPlan(fullPlan, "C11", heatingUnsupported = false, ventilationUnsupported = true)
        assertTrue(c11HeatOnly.leftRearHeating)
        assertTrue(c11HeatOnly.rightRearHeating)
        assertFalse(c11HeatOnly.leftRearVent)
        assertFalse(c11HeatOnly.rightRearVent)

        assertEquals("主驾加热2档", Commands.buildSeatHeating("left_front", 2).label)
        assertEquals("副驾加热2档", Commands.buildSeatHeating("right_front", 2).label)
        assertEquals("二排左加热2档", Commands.buildSeatHeating("left_rear", 2).label)
        assertEquals("二排右加热关闭", Commands.buildSeatHeating("right_rear", 0).label)
        assertEquals("二排左通风2档", Commands.buildSeatVentilation("left_rear", 2).label)
        assertEquals("二排右通风1档", Commands.buildSeatVentilation("right_rear", 1).label)
    }
}
