package com.leapauto.app

import android.content.Context
import com.leapauto.app.bluetooth.BleCredentialScope
import com.leapauto.app.bluetooth.BleCertificateSync
import com.leapauto.app.bluetooth.BleKeyCertificate
import org.json.JSONArray
import org.json.JSONObject

/** 车型配置下拉选项，使用短车型名便于用户识别和维护。 */
val SUPPORTED_VEHICLE_MODELS = listOf(
    "C01", "B01", "T03", "C11", "C16", "D99", "D19", "B05", "A05",
    "B10", "C10", "A10", "Lafa5"
)

/** 会话与操作密码的本地持久化（应用私有存储）。 */
class SessionStore(context: Context) {

    enum class VehiclePowerType { PURE_ELECTRIC, RANGE_EXTENDER }

    /** 用户确认的车型配置，按 VIN 隔离保存；未设置车型时由调用方回填会话 cartype。 */
    data class VehicleConfig(
        val modelYear: String = "",
        val powerType: VehiclePowerType? = null,
        val model: String = "",
        val color: String = "",
        val nickname: String = ""
    )

    data class WidgetSnapshot(
        val vin: String,
        val carType: String,
        val range: String,
        val soc: Int,
        val fuelSoc: Int? = null,
        val updated: String,
        val powerType: VehiclePowerType? = null,
        val electricRange: String? = null,
        val fuelRange: String? = null,
        val electricTotalRange: String? = null,
        val fuelTotalRange: String? = null,
        val statusLabel: String = "",
        val locked: Boolean? = null,
        val acEnabled: Boolean? = null,
        val acTone: ClimateTemperatureTone = ClimateTemperatureTone.DEFAULT,
        val chargingPower: String? = null,
        val chargeState: Int? = null,
        val chargeRemainTime: String? = null,
        val chargeSoc: Int? = null,
        val capturedAt: Long = 0L,
        val lastSuccessAt: Long = 0L,
        val sessionGeneration: Long = 0L,
        val driving: Boolean? = null,
        val trunkState: TrunkState = TrunkState.UNKNOWN,
        val sentryEnabled: Boolean? = null,
        val windowOpen: Boolean? = null,
        val cabinTemperature: String? = null
    )

    enum class WidgetAccess { NO_SESSION, CONTROL }

    /**
     * Widget access is governed by the current app session, not the age of the
     * last successful snapshot. A parked vehicle may legitimately remain still
     * for hours; the next scheduled refresh is responsible for updating it.
     */
    @Suppress("UNUSED_PARAMETER")
    fun widgetAccess(snapshot: WidgetSnapshot?, session: Session, now: Long = System.currentTimeMillis()): WidgetAccess {
        if (session.oldAuth == null || session.newAuth == null || session.selectedVin.isBlank()) return WidgetAccess.NO_SESSION
        // Refresh age is intentionally not a gate, but a widget without a
        // snapshot for the current vehicle/session must never send a command.
        if (snapshot == null || snapshot.vin != session.selectedVin || snapshot.sessionGeneration != session.generation) {
            return WidgetAccess.NO_SESSION
        }
        if (prefs.getBoolean(WIDGET_AUTH_INVALID, false)) return WidgetAccess.NO_SESSION
        return WidgetAccess.CONTROL
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("leap_session", Context.MODE_PRIVATE)
    private val appPrefs = appContext.getSharedPreferences("leap_app_preferences", Context.MODE_PRIVATE)
    private val secureValues = SecureValueStore(context, prefs)

    /**
     * 仅读取当前车型代码，不触发 Keystore 解密与整会话反序列化。
     * 供 3D 支持判定等高频只读路径使用。
     */
    fun loadSelectedCarType(): String = prefs.getString("carType", "") ?: ""

    fun load(): Session = synchronized(SESSION_LOCK) {
        val existingDeviceId = prefs.getString("deviceId", null)?.takeIf { it.isNotBlank() }
        val deviceId = existingDeviceId ?: Crypto.randomDeviceId().also {
            prefs.edit().putString("deviceId", it).apply()
        }
        val s = Session(
            deviceId = deviceId,
            generation = prefs.getLong(SESSION_GENERATION, 0L)
        )
        s.phone = secureValues.getString("phone") ?: ""
        secureValues.getString("oldAuth")?.takeIf { it.isNotBlank() }?.let {
            s.oldAuth = OldAuth.fromJson(JSONObject(it))
        }
        secureValues.getString("newAuth")?.takeIf { it.isNotBlank() }?.let {
            s.newAuth = NewAuth.fromJson(JSONObject(it))
        }
        s.selectedVin = prefs.getString("vin", "") ?: ""
        s.selectedCarType = prefs.getString("carType", "") ?: ""
        s.selectedNickname = prefs.getString("nickname", "") ?: ""
        s.selectedYear = prefs.getString("year", "") ?: ""
        s.smDeviceId = prefs.getString("smDeviceId", "") ?: ""
        prefs.getString("route", null)?.takeIf { it.isNotBlank() }?.let {
            s.route = RouteData.fromJson(JSONObject(it))
        }
        prefs.getString("hvacCapability", null)?.takeIf { it.isNotBlank() }?.let {
            s.hvacCapability = HvacCapability.fromJson(JSONObject(it))
        }
        s
    }

    /** Returns false when this session predates a logout and must not restore credentials. */
    fun save(s: Session): Boolean = synchronized(SESSION_LOCK) {
        val currentGen = prefs.getLong(SESSION_GENERATION, 0L)
        if (s.oldAuth == null && s.generation != currentGen) return false
        val editor = prefs.edit()
            .putLong(SESSION_GENERATION, currentGen)
            .putString("deviceId", s.deviceId)
        secureValues.putString(editor, "phone", s.phone)
        secureValues.putString(editor, "oldAuth", s.oldAuth?.toJson()?.toString() ?: "")
        secureValues.putString(editor, "newAuth", s.newAuth?.toJson()?.toString() ?: "")
        editor
            .putString("vin", s.selectedVin)
            .putString("carType", s.selectedCarType)
            .putString("nickname", s.selectedNickname)
            .putString("year", s.selectedYear)
            .putString("smDeviceId", s.smDeviceId)
            .putString("route", s.route?.toJson()?.toString() ?: "")
            .putString("hvacCapability", s.hvacCapability.toJson().toString())
            .commit()
        true
    }

    internal fun mergeBackgroundCredentials(snapshot: BackgroundSession, live: Session): Boolean = synchronized(SESSION_LOCK) {
        // Keep the existing store -> session lock order used by save().
        synchronized(live) {
            if (!snapshot.canMergeCredentials(live) || !snapshot.canMergeCredentials(load())) return false
            val editor = prefs.edit()
            secureValues.putString(editor, "oldAuth", snapshot.request.oldAuth?.toJson()?.toString().orEmpty())
            secureValues.putString(editor, "newAuth", snapshot.request.newAuth?.toJson()?.toString().orEmpty())
            if (!editor.commit()) return false
            snapshot.mergeCredentials(live)
        }
    }

    fun clear() = synchronized(SESSION_LOCK) {
        val nextGeneration = prefs.getLong(SESSION_GENERATION, 0L) + 1L
        val savedDeviceId = prefs.getString("deviceId", null)
        val editor = prefs.edit().clear().putLong(SESSION_GENERATION, nextGeneration)
        if (!savedDeviceId.isNullOrBlank()) {
            editor.putString("deviceId", savedDeviceId)
        }
        editor.commit()
    }

    fun saveVehicles(vehicles: List<Vehicle>) = synchronized(SESSION_LOCK) {
        val array = JSONArray()
        vehicles.forEach { array.put(it.toJson()) }
        prefs.edit().putString("vehicles", array.toString()).apply()
    }

    fun loadVehicles(): List<Vehicle> = synchronized(SESSION_LOCK) {
        val raw = prefs.getString("vehicles", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { Vehicle.fromJson(it) }
            }
        }.getOrDefault(emptyList())
    }

    fun loadBluetoothKeyCertificate(accountId: String, vin: String): BleKeyCertificate? = synchronized(SESSION_LOCK) {
        if (accountId.isBlank() || vin.isBlank()) return null
        val key = BleCredentialScope.storageKey(accountId, vin)
        val raw = secureValues.getString(key) ?: return null
        runCatching {
            val json = JSONObject(raw)
            if (json.optString("requestDeviceId") != prefs.getString("deviceId", "")) return null
            BleKeyCertificate.fromJson(json, vin)
        }.getOrElse {
            prefs.edit().remove(key).apply()
            null
        }
    }

    fun completeBluetoothCertificateSync(
        sync: BleCertificateSync,
        refreshed: Session,
        certificate: BleKeyCertificate
    ): Boolean = synchronized(SESSION_LOCK) {
        if (!sync.canCommit(load(), refreshed, certificate)) return false
        // Commit refreshed credentials and their certificate together without overwriting device preferences.
        val editor = prefs.edit().putString("deviceId", refreshed.deviceId)
            .putString("route", refreshed.route?.toJson()?.toString() ?: "")
        secureValues.putString(editor, "oldAuth", refreshed.oldAuth?.toJson()?.toString().orEmpty())
        secureValues.putString(editor, "newAuth", refreshed.newAuth?.toJson()?.toString().orEmpty())
        secureValues.putString(editor, BleCredentialScope.storageKey(sync.identity.accountId, sync.identity.vin),
            certificate.toJson().put("requestDeviceId", refreshed.deviceId).toString())
        editor.commit()
    }

    fun loadOpPassword(): String? = secureValues.getString("op_password")?.takeIf { it.matches(Regex("\\d{4}")) }

    fun saveOpPassword(password: String) {
        require(password.isBlank() || password.matches(Regex("\\d{4}"))) { "操作密码必须为 4 位数字" }
        secureValues.putString(prefs.edit(), "op_password", password).commit()
    }

    /** 快捷空调默认温度（本地缓存偏好）。 */
    fun loadAcTemp(): Int = prefs.getInt("ac_temp", 24)

    fun saveAcTemp(temperature: Int) {
        prefs.edit().putInt("ac_temp", temperature).apply()
    }

    /** 健康充电目标上限百分比（按 VIN 隔离存储，默认 80%）。 */
    fun loadHealthyChargeLimit(vin: String): Int {
        if (vin.isBlank()) return 80
        val key = "healthy_charge_limit_$vin"
        return prefs.getInt(key, 80)
    }

    fun saveHealthyChargeLimit(vin: String, soc: Int) {
        if (vin.isBlank()) return
        val key = "healthy_charge_limit_$vin"
        prefs.edit().putInt(key, soc.coerceIn(50, 100)).apply()
    }

    /** 电池健康充电开关状态（按 VIN 隔离存储，默认开启）。 */
    fun loadHealthyChargeEnabled(vin: String): Boolean {
        if (vin.isBlank()) return true
        val key = "healthy_charge_enabled_$vin"
        return prefs.getBoolean(key, true)
    }

    fun saveHealthyChargeEnabled(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        val key = "healthy_charge_enabled_$vin"
        prefs.edit().putBoolean(key, enabled).apply()
    }

    // 预约充电设置（默认 23:00 开始，次日 07:00 结束）
    fun loadScheduledChargeEnabled(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_charge_enabled_$vin", false)
    }

    fun saveScheduledChargeEnabled(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_charge_enabled_$vin", enabled).apply()
    }

    fun loadScheduledChargeStartTime(vin: String): String {
        if (vin.isBlank()) return "23:00"
        return prefs.getString("scheduled_charge_start_time_$vin", "23:00") ?: "23:00"
    }

    /** 仅返回已从车端同步或用户明确保存过的预约开始时间；从未配置过则返回 null，避免小组件展示假默认时间。 */
    fun loadStoredScheduledChargeStartTime(vin: String): String? {
        if (vin.isBlank()) return null
        return prefs.getString("scheduled_charge_start_time_$vin", null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    fun saveScheduledChargeStartTime(vin: String, time: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_charge_start_time_$vin", time).apply()
    }

    fun loadScheduledChargeEndTime(vin: String): String {
        if (vin.isBlank()) return "07:00"
        return prefs.getString("scheduled_charge_end_time_$vin", "07:00") ?: "07:00"
    }

    fun saveScheduledChargeEndTime(vin: String, time: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_charge_end_time_$vin", time).apply()
    }

    /** 预约充电到达停止时间未达上限时，是否继续充电（默认开启）。 */
    fun loadScheduledChargeContinueUntilLimit(vin: String): Boolean {
        if (vin.isBlank()) return true
        return prefs.getBoolean("scheduled_charge_continue_until_limit_$vin", true)
    }

    fun saveScheduledChargeContinueUntilLimit(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_charge_continue_until_limit_$vin", enabled).apply()
    }

    /** 预约充电循环方式：0=单次，1=周期重复（默认 1）。 */
    fun loadScheduledChargeCirculation(vin: String): Int {
        if (vin.isBlank()) return 1
        return prefs.getInt("scheduled_charge_circulation_$vin", 1)
    }

    fun saveScheduledChargeCirculation(vin: String, circulation: Int) {
        if (vin.isBlank()) return
        prefs.edit().putInt("scheduled_charge_circulation_$vin", circulation).apply()
    }

    /** 预约充电重复周期：车端原生 7 位 0/1 掩码，如 "1,1,1,1,1,1,1"（默认全周）。 */
    fun loadScheduledChargeCycles(vin: String): String {
        if (vin.isBlank()) return "1,1,1,1,1,1,1"
        return prefs.getString("scheduled_charge_cycles_$vin", "1,1,1,1,1,1,1") ?: "1,1,1,1,1,1,1"
    }

    fun saveScheduledChargeCycles(vin: String, cycles: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_charge_cycles_$vin", ChargePlanCyclesHelper.toVehicleMask(cycles)).apply()
    }

    // 预约电池预热设置（默认 23:00 开始）
    fun loadScheduledPreheatEnabled(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_preheat_enabled_$vin", false)
    }

    fun saveScheduledPreheatEnabled(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_preheat_enabled_$vin", enabled).apply()
    }

    fun loadScheduledPreheatStartTime(vin: String): String {
        if (vin.isBlank()) return "23:00"
        return prefs.getString("scheduled_preheat_start_time_$vin", "23:00") ?: "23:00"
    }

    fun saveScheduledPreheatStartTime(vin: String, time: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_preheat_start_time_$vin", time).apply()
    }

    /** 预约电池预热重复周期：车端原生 7 位 0/1 掩码，如 "1,1,1,1,1,1,1"（默认全周）。 */
    fun loadScheduledPreheatDays(vin: String): String {
        if (vin.isBlank()) return "1,1,1,1,1,1,1"
        return prefs.getString("scheduled_preheat_days_$vin", "1,1,1,1,1,1,1") ?: "1,1,1,1,1,1,1"
    }

    fun saveScheduledPreheatDays(vin: String, days: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_preheat_days_$vin", ChargePlanCyclesHelper.toVehicleMask(days)).apply()
    }

    // 定时空调设置（cmdid=171，默认制热 32℃、7 挡、内循环、前挡出风）
    fun loadScheduledAcEnabled(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_enabled_$vin", false)
    }

    fun saveScheduledAcEnabled(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_enabled_$vin", enabled).apply()
    }

    fun loadScheduledAcStartTime(vin: String): String {
        if (vin.isBlank()) return "07:30"
        return prefs.getString("scheduled_ac_start_time_$vin", "07:30") ?: "07:30"
    }

    fun saveScheduledAcStartTime(vin: String, time: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_ac_start_time_$vin", time).apply()
    }

    /** 定时空调重复周期：车端原生 7 位 0/1 掩码，如 "1,1,1,1,1,1,1"（默认全周）。 */
    fun loadScheduledAcDays(vin: String): String {
        if (vin.isBlank()) return "1,1,1,1,1,1,1"
        return prefs.getString("scheduled_ac_days_$vin", "1,1,1,1,1,1,1") ?: "1,1,1,1,1,1,1"
    }

    fun saveScheduledAcDays(vin: String, days: String) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_ac_days_$vin", ChargePlanCyclesHelper.toVehicleMask(days)).apply()
    }

    fun loadScheduledAcTemperature(vin: String): Int {
        if (vin.isBlank()) return 32
        return prefs.getInt("scheduled_ac_temperature_$vin", 32)
    }

    fun saveScheduledAcTemperature(vin: String, temperature: Int) {
        if (vin.isBlank()) return
        prefs.edit().putInt("scheduled_ac_temperature_$vin", temperature).apply()
    }

    fun loadScheduledAcWindLevel(vin: String): Int {
        if (vin.isBlank()) return 7
        return prefs.getInt("scheduled_ac_wind_level_$vin", 7)
    }

    fun saveScheduledAcWindLevel(vin: String, windLevel: Int) {
        if (vin.isBlank()) return
        prefs.edit().putInt("scheduled_ac_wind_level_$vin", windLevel).apply()
    }

    fun loadScheduledAcMode(vin: String): String {
        if (vin.isBlank()) return ScheduledAcMode.HOT.name
        return prefs.getString("scheduled_ac_mode_$vin", ScheduledAcMode.HOT.name)
            ?: ScheduledAcMode.HOT.name
    }

    fun saveScheduledAcMode(vin: String, mode: ScheduledAcMode) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_ac_mode_$vin", mode.name).apply()
    }

    fun loadScheduledAcCircle(vin: String): String {
        if (vin.isBlank()) return AirCircle.INNER.name
        return prefs.getString("scheduled_ac_circle_$vin", AirCircle.INNER.name)
            ?: AirCircle.INNER.name
    }

    fun saveScheduledAcCircle(vin: String, circle: AirCircle) {
        if (vin.isBlank()) return
        prefs.edit().putString("scheduled_ac_circle_$vin", circle.name).apply()
    }

    fun loadScheduledAcDefrost(vin: String): Boolean {
        if (vin.isBlank()) return true
        return prefs.getBoolean("scheduled_ac_defrost_$vin", true)
    }

    fun saveScheduledAcDefrost(vin: String, defrost: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_defrost_$vin", defrost).apply()
    }

    fun loadScheduledAcCloseWindows(vin: String): Boolean {
        if (vin.isBlank()) return true
        return prefs.getBoolean("scheduled_ac_close_windows_$vin", true)
    }

    fun saveScheduledAcCloseWindows(vin: String, closeWindows: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_close_windows_$vin", closeWindows).apply()
    }

    fun loadScheduledAcCloseSunshade(vin: String): Boolean {
        if (vin.isBlank()) return true
        return prefs.getBoolean("scheduled_ac_close_sunshade_$vin", true)
    }

    fun saveScheduledAcCloseSunshade(vin: String, closeSunshade: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_close_sunshade_$vin", closeSunshade).apply()
    }

    fun loadScheduledAcDriverHeating(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_driver_heating_$vin", false)
    }

    fun saveScheduledAcDriverHeating(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_driver_heating_$vin", enabled).apply()
    }

    fun loadScheduledAcDriverVent(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_driver_vent_$vin", false)
    }

    fun saveScheduledAcDriverVent(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_driver_vent_$vin", enabled).apply()
    }

    fun loadScheduledAcPassengerHeating(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_passenger_heating_$vin", false)
    }

    fun saveScheduledAcPassengerHeating(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_passenger_heating_$vin", enabled).apply()
    }

    fun loadScheduledAcPassengerVent(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_passenger_vent_$vin", false)
    }

    fun saveScheduledAcPassengerVent(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_passenger_vent_$vin", enabled).apply()
    }

    fun loadScheduledAcSteeringWheelHeating(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_steering_wheel_heating_$vin", false)
    }

    fun saveScheduledAcSteeringWheelHeating(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_steering_wheel_heating_$vin", enabled).apply()
    }

    fun loadScheduledAcLeftRearHeating(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_left_rear_heating_$vin", false)
    }

    fun saveScheduledAcLeftRearHeating(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_left_rear_heating_$vin", enabled).apply()
    }

    fun loadScheduledAcLeftRearVent(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_left_rear_vent_$vin", false)
    }

    fun saveScheduledAcLeftRearVent(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_left_rear_vent_$vin", enabled).apply()
    }

    fun loadScheduledAcRightRearHeating(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_right_rear_heating_$vin", false)
    }

    fun saveScheduledAcRightRearHeating(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_right_rear_heating_$vin", enabled).apply()
    }

    fun loadScheduledAcRightRearVent(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.getBoolean("scheduled_ac_right_rear_vent_$vin", false)
    }

    fun saveScheduledAcRightRearVent(vin: String, enabled: Boolean) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_right_rear_vent_$vin", enabled).apply()
    }

    fun hasScheduledAcComfortConfigured(vin: String): Boolean {
        if (vin.isBlank()) return false
        return prefs.contains("scheduled_ac_comfort_configured_$vin")
    }

    fun markScheduledAcComfortConfigured(vin: String) {
        if (vin.isBlank()) return
        prefs.edit().putBoolean("scheduled_ac_comfort_configured_$vin", true).apply()
    }

    fun loadScheduledAcCapability(vin: String): ScheduledAcCapability {
        if (vin.isBlank()) return ScheduledAcCapability.UNKNOWN
        return if (appPrefs.getBoolean("scheduled_ac_supported_$vin", false)) {
            ScheduledAcCapability.SUPPORTED
        } else {
            ScheduledAcCapability.UNKNOWN
        }
    }

    fun saveScheduledAcCapability(vin: String, capability: ScheduledAcCapability) {
        if (vin.isBlank()) return
        appPrefs.edit()
            .putBoolean("scheduled_ac_supported_$vin", capability == ScheduledAcCapability.SUPPORTED)
            .apply()
    }

    /** 按 VIN 记录车端明确返回不支持二排座椅加热/通风的学习结论，避免无硬件车型固件报 0 时持续误显。 */
    fun isRearSeatHeatingUnsupported(vin: String): Boolean {
        if (vin.isBlank()) return false
        return appPrefs.getBoolean("rear_seat_heating_unsupported_$vin", false)
    }

    fun saveRearSeatHeatingUnsupported(vin: String, unsupported: Boolean) {
        if (vin.isBlank()) return
        appPrefs.edit().putBoolean("rear_seat_heating_unsupported_$vin", unsupported).apply()
    }

    fun isRearSeatVentilationUnsupported(vin: String): Boolean {
        if (vin.isBlank()) return false
        return appPrefs.getBoolean("rear_seat_vent_unsupported_$vin", false)
    }

    fun saveRearSeatVentilationUnsupported(vin: String, unsupported: Boolean) {
        if (vin.isBlank()) return
        appPrefs.edit().putBoolean("rear_seat_vent_unsupported_$vin", unsupported).apply()
    }

    fun clearRearSeatUnsupportedFlags(vin: String) {
        if (vin.isBlank()) return
        appPrefs.edit()
            .remove("rear_seat_heating_unsupported_$vin")
            .remove("rear_seat_vent_unsupported_$vin")
            .apply()
    }

    /** 用户确认的车型配置，按 VIN 隔离保存，避免多车续航规则串用。 */
    fun loadVehicleConfig(
        vin: String,
        defaultModel: String = "",
        defaultNickname: String = "",
        defaultYear: String = "",
        defaultPowerType: VehiclePowerType? = null
    ): VehicleConfig {
        if (vin.isBlank()) return VehicleConfig()
        val prefix = VehicleConfigStorageKeys.prefix(vin) ?: return VehicleConfig()
        val storedType = when (appPrefs.getString(prefix + "power_type", null)) {
            "pure_electric" -> VehiclePowerType.PURE_ELECTRIC
            "range_extender" -> VehiclePowerType.RANGE_EXTENDER
            else -> null
        }
        val type = VehiclePowerTypeResolver.fromVehicleConfig(
            vin = vin,
            configuredPowerType = storedType,
            carType = defaultModel,
            defaultPowerType = defaultPowerType,
            vehicles = loadVehicles()
        )
        val storedModel = appPrefs.getString(prefix + "model", "")?.trim().orEmpty()
        val selectedModel = storedModel.ifBlank { defaultModel.trim() }
        val storedColor = appPrefs.getString(prefix + "color", "")?.trim().orEmpty()
        val storedYear = appPrefs.getString(prefix + "model_year", "")?.trim().orEmpty()
        val selectedYear = storedYear.ifBlank { defaultYear.trim() }
        val storedNickname = appPrefs.getString(prefix + "nickname", "")?.trim().orEmpty()
        val selectedNickname = storedNickname.ifBlank { defaultNickname.trim() }
        return VehicleConfig(
            modelYear = selectedYear,
            powerType = type,
            model = selectedModel,
            color = VehicleAppearanceCatalog.normalizeColor(selectedModel, storedColor).orEmpty(),
            nickname = selectedNickname
        )
    }

    fun saveVehicleConfig(vin: String, config: VehicleConfig) {
        if (vin.isBlank()) return
        val prefix = VehicleConfigStorageKeys.prefix(vin) ?: return
        val normalizedModel = VehicleConfigConfirmationPolicy.normalizeModel(config.model)
        val normalizedColor = VehicleAppearanceCatalog.normalizeColor(normalizedModel, config.color)
        val confirmationSchema = VehicleConfigConfirmationPolicy.schemaToPersist(
            model = normalizedModel.orEmpty(),
            modelYear = config.modelYear,
            powerType = config.powerType,
            color = normalizedColor
        )
        appPrefs.edit()
            .putString(prefix + "model_year", config.modelYear.trim())
            .putString(prefix + "model", normalizedModel ?: config.model.trim())
            .putString(prefix + "nickname", config.nickname.trim())
            .apply {
                if (normalizedColor == null) remove(prefix + "color")
                else putString(prefix + "color", normalizedColor)
            }
            .apply {
                if (config.powerType == null) remove(prefix + "power_type")
                else putString(prefix + "power_type", if (config.powerType == VehiclePowerType.PURE_ELECTRIC) "pure_electric" else "range_extender")
                confirmationSchema?.let {
                    VehicleConfigConfirmationPolicy.confirmationPreferenceKey(vin)?.let { key ->
                        putInt(key, it)
                    }
                } ?: VehicleConfigConfirmationPolicy.confirmationPreferenceKey(vin)?.let { key ->
                    remove(key)
                }
            }
            .apply()
    }

    fun saveVehiclePowerType(vin: String, powerType: VehiclePowerType) {
        if (vin.isBlank()) return
        val prefix = VehicleConfigStorageKeys.prefix(vin) ?: return
        appPrefs.edit()
            .putString(prefix + "power_type", if (powerType == VehiclePowerType.PURE_ELECTRIC) "pure_electric" else "range_extender")
            .putBoolean(prefix + "power_type_confirmed", true)
            .apply()
    }

    fun isVehiclePowerTypeConfirmed(vin: String): Boolean {
        if (vin.isBlank()) return false
        val prefix = VehicleConfigStorageKeys.prefix(vin) ?: return false
        return appPrefs.getBoolean(prefix + "power_type_confirmed", false)
    }

    fun clearVehiclePowerTypeConfirmation(vin: String) {
        if (vin.isBlank()) return
        val prefix = VehicleConfigStorageKeys.prefix(vin) ?: return
        appPrefs.edit().remove(prefix + "power_type_confirmed").apply()
    }

    fun isVehicleConfigConfirmed(vin: String): Boolean {
        val key = VehicleConfigConfirmationPolicy.confirmationPreferenceKey(vin) ?: return false
        val storedSchemaVersion = appPrefs.getInt(key, 0)
        if (!VehicleConfigConfirmationPolicy.isConfirmed(storedSchemaVersion)) return false
        val config = loadVehicleConfig(vin)
        return VehicleConfigConfirmationPolicy.isValid(
            model = config.model,
            modelYear = config.modelYear,
            powerType = config.powerType,
            color = config.color
        )
    }

    /** Shared with 我的: missing preference remains opt-in for verification by default. */
    fun loadWidgetSensitiveActionVerificationEnabled(): Boolean =
        appPrefs.getBoolean(
            WIDGET_SENSITIVE_ACTION_VERIFICATION_ENABLED,
            WidgetControlSecurity.DEFAULT_VERIFICATION_ENABLED
        )

    /** Refreshes widget PendingIntents immediately after the 我的 setting changes. */
    fun saveWidgetSensitiveActionVerificationEnabled(enabled: Boolean) {
        appPrefs.edit().putBoolean(WIDGET_SENSITIVE_ACTION_VERIFICATION_ENABLED, enabled).apply()
        ControlWidget.refreshData(appContext)
    }

    fun loadWidgetBackgroundStyle(): Int =
        appPrefs.getInt(WIDGET_BACKGROUND_STYLE, WIDGET_BG_STYLE_DEFAULT)

    fun saveWidgetBackgroundStyle(style: Int) {
        appPrefs.edit().putInt(WIDGET_BACKGROUND_STYLE, style).apply()
        ControlWidget.refreshAppearance(appContext)
    }

    fun loadWidgetOpacity(): Int =
        appPrefs.getInt(WIDGET_OPACITY, WIDGET_OPACITY_OPAQUE).takeIf { it in WIDGET_OPACITY_OPTIONS }
            ?: WIDGET_OPACITY_OPAQUE

    fun saveWidgetOpacity(opacity: Int) {
        require(opacity in WIDGET_OPACITY_OPTIONS) { "不支持的小组件透明度" }
        appPrefs.edit().putInt(WIDGET_OPACITY, opacity).apply()
        ControlWidget.refreshAppearance(appContext)
    }

    /** 最近一次成功同步的小组件数据，用于网络短暂失败时保留可读状态。 */
    fun saveWidgetSnapshot(vin: String, carType: String, range: String, soc: Int, updated: String) {
        saveWidgetSnapshot(
            vin = vin,
            carType = carType,
            range = range,
            soc = soc,
            updated = updated,
            statusLabel = "",
            locked = null,
            acEnabled = null,
            chargingPower = null,
            capturedAt = 0L,
            lastSuccessAt = 0L,
            sessionGeneration = load().generation
        )
    }

    fun saveWidgetSnapshot(
        vin: String,
        carType: String,
        range: String,
        soc: Int,
        fuelSoc: Int? = null,
        updated: String,
        powerType: VehiclePowerType? = null,
        electricRange: String? = null,
        fuelRange: String? = null,
        electricTotalRange: String? = null,
        fuelTotalRange: String? = null,
        statusLabel: String,
        locked: Boolean?,
        acEnabled: Boolean?,
        acTone: ClimateTemperatureTone = ClimateTemperatureTone.DEFAULT,
        chargingPower: String?,
        chargeState: Int? = null,
        chargeRemainTime: String? = null,
        chargeSoc: Int? = null,
        capturedAt: Long = System.currentTimeMillis(),
        lastSuccessAt: Long = capturedAt,
        sessionGeneration: Long = load().generation,
        driving: Boolean? = null,
        trunkState: TrunkState? = null,
        sentryEnabled: Boolean? = null,
        windowOpen: Boolean? = null,
        cabinTemperature: String? = null
    ) {
        val previousTrunkState = if (vin == prefs.getString("widget_snapshot_vin", "") &&
            prefs.contains("widget_snapshot_trunk_open")
        ) {
            TrunkState.fromPersisted(prefs.getBoolean("widget_snapshot_trunk_open", false))
        } else {
            TrunkState.UNKNOWN
        }
        val storedTrunkState = trunkState ?: previousTrunkState
        prefs.edit()
            .putString("widget_snapshot_vin", vin)
            .putString("widget_snapshot_car_type", carType)
            .putString("widget_snapshot_range", range.trim().removeSuffix("km").trim())
            .putInt("widget_snapshot_soc", soc)
            .apply {
                if (fuelSoc == null) remove("widget_snapshot_fuel_soc")
                else putInt("widget_snapshot_fuel_soc", fuelSoc.coerceIn(0, 100))
            }
            .putString("widget_snapshot_updated", updated)
            .apply {
                if (powerType == null) remove("widget_snapshot_power_type")
                else putString("widget_snapshot_power_type", powerType.name)
            }
            .apply {
                if (electricRange == null) remove("widget_snapshot_electric_range")
                else putString("widget_snapshot_electric_range", electricRange.trim().removeSuffix("km").trim())
            }
            .apply {
                if (fuelRange == null) remove("widget_snapshot_fuel_range")
                else putString("widget_snapshot_fuel_range", fuelRange.trim().removeSuffix("km").trim())
            }
            .apply {
                if (electricTotalRange == null) remove("widget_snapshot_electric_total_range")
                else putString("widget_snapshot_electric_total_range", electricTotalRange.trim().removeSuffix("km").trim())
            }
            .apply {
                if (fuelTotalRange == null) remove("widget_snapshot_fuel_total_range")
                else putString("widget_snapshot_fuel_total_range", fuelTotalRange.trim().removeSuffix("km").trim())
            }
            .putString("widget_snapshot_status_label", statusLabel)
            .apply {
                if (locked == null) remove("widget_snapshot_locked")
                else putBoolean("widget_snapshot_locked", locked)
            }
            .apply {
                if (acEnabled == null) remove("widget_snapshot_ac_enabled")
                else putBoolean("widget_snapshot_ac_enabled", acEnabled)
            }
            .apply {
                if (acTone == ClimateTemperatureTone.DEFAULT) remove("widget_snapshot_ac_tone")
                else putString("widget_snapshot_ac_tone", acTone.name)
            }
            .putString("widget_snapshot_charging_power", chargingPower ?: "")
            .apply {
                if (chargeSoc == null) remove("widget_snapshot_charge_soc")
                else putInt("widget_snapshot_charge_soc", chargeSoc)
            }
            .apply {
                if (chargeState == null) remove("widget_snapshot_charge_state")
                else putInt("widget_snapshot_charge_state", chargeState)
            }
            .apply {
                if (chargeRemainTime.isNullOrBlank()) remove("widget_snapshot_charge_remain_time")
                else putString("widget_snapshot_charge_remain_time", chargeRemainTime)
            }
            .putLong("widget_snapshot_captured_at", capturedAt)
            .putLong("widget_snapshot_last_success_at", lastSuccessAt)
            .putLong("widget_snapshot_generation", sessionGeneration)
            .apply { if (driving == null) remove("widget_snapshot_driving") else putBoolean("widget_snapshot_driving", driving) }
            .apply {
                if (storedTrunkState == TrunkState.UNKNOWN) remove("widget_snapshot_trunk_open")
                else putBoolean("widget_snapshot_trunk_open", storedTrunkState == TrunkState.OPEN)
            }
            .apply {
                if (sentryEnabled == null) remove("widget_snapshot_sentry_enabled")
                else putBoolean("widget_snapshot_sentry_enabled", sentryEnabled)
            }
            .apply {
                if (windowOpen == null) remove("widget_snapshot_window_open")
                else putBoolean("widget_snapshot_window_open", windowOpen)
            }
            .apply {
                if (cabinTemperature == null) remove("widget_snapshot_cabin_temp")
                else putString("widget_snapshot_cabin_temp", cabinTemperature)
            }
            .remove(WIDGET_AUTH_INVALID)
            .apply()

        com.leapauto.app.tiles.TilePromptHelper.requestTilesUpdate(appContext)
    }

    fun loadWidgetSnapshot(vin: String): WidgetSnapshot? {
        if (vin.isBlank() || prefs.getString("widget_snapshot_vin", "") != vin) return null
        val range = prefs.getString("widget_snapshot_range", null)
            ?.trim()
            ?.removeSuffix("km")
            ?.trim()
            ?.removeSuffix("k")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return WidgetSnapshot(
            vin = vin,
            carType = prefs.getString("widget_snapshot_car_type", "") ?: "",
            range = range,
            soc = prefs.getInt("widget_snapshot_soc", 0).coerceIn(0, 100),
            fuelSoc = if (prefs.contains("widget_snapshot_fuel_soc")) {
                prefs.getInt("widget_snapshot_fuel_soc", 0).coerceIn(0, 100)
            } else {
                null
            },
            updated = prefs.getString("widget_snapshot_updated", "") ?: "",
            powerType = prefs.getString("widget_snapshot_power_type", null)?.let {
                runCatching { VehiclePowerType.valueOf(it) }.getOrNull()
            },
            electricRange = prefs.getString("widget_snapshot_electric_range", null),
            fuelRange = prefs.getString("widget_snapshot_fuel_range", null),
            electricTotalRange = prefs.getString("widget_snapshot_electric_total_range", null),
            fuelTotalRange = prefs.getString("widget_snapshot_fuel_total_range", null),
            statusLabel = prefs.getString("widget_snapshot_status_label", "") ?: "",
            locked = if (prefs.contains("widget_snapshot_locked")) {
                prefs.getBoolean("widget_snapshot_locked", false)
            } else {
                null
            },
            acEnabled = if (prefs.contains("widget_snapshot_ac_enabled")) {
                prefs.getBoolean("widget_snapshot_ac_enabled", false)
            } else {
                null
            },
            acTone = prefs.getString("widget_snapshot_ac_tone", null)?.let {
                runCatching { ClimateTemperatureTone.valueOf(it) }.getOrNull()
            } ?: ClimateTemperatureTone.DEFAULT,
            chargingPower = prefs.getString("widget_snapshot_charging_power", "")
                ?.takeIf { it.isNotBlank() },
            chargeState = if (prefs.contains("widget_snapshot_charge_state")) {
                prefs.getInt("widget_snapshot_charge_state", 0)
            } else {
                null
            },
            chargeRemainTime = prefs.getString("widget_snapshot_charge_remain_time", null)
                ?.takeIf { it.isNotBlank() },
            chargeSoc = if (prefs.contains("widget_snapshot_charge_soc")) prefs.getInt("widget_snapshot_charge_soc", 0) else null,
            capturedAt = prefs.getLong("widget_snapshot_captured_at", 0L),
            lastSuccessAt = prefs.getLong("widget_snapshot_last_success_at", 0L),
            sessionGeneration = prefs.getLong("widget_snapshot_generation", 0L)
            ,driving = if (prefs.contains("widget_snapshot_driving")) {
                prefs.getBoolean("widget_snapshot_driving", false)
            } else {
                null
            },
            trunkState = if (prefs.contains("widget_snapshot_trunk_open")) {
                TrunkState.fromPersisted(prefs.getBoolean("widget_snapshot_trunk_open", false))
            } else {
                TrunkState.UNKNOWN
            },
            sentryEnabled = if (prefs.contains("widget_snapshot_sentry_enabled")) {
                prefs.getBoolean("widget_snapshot_sentry_enabled", false)
            } else {
                null
            },
            windowOpen = if (prefs.contains("widget_snapshot_window_open")) {
                prefs.getBoolean("widget_snapshot_window_open", false)
            } else {
                null
            },
            cabinTemperature = prefs.getString("widget_snapshot_cabin_temp", null)?.takeIf { it.isNotBlank() }
        )
    }

    fun loadSelectedWidgetSnapshot(): WidgetSnapshot? =
        loadWidgetSnapshot(prefs.getString("vin", "") ?: "")

    /** Invalidates widget data after terminal authentication failure without logging out the app session. */
    fun invalidateWidgetSnapshot() {
        prefs.edit()
            .remove("widget_snapshot_vin")
            .remove("widget_snapshot_captured_at")
            .remove("widget_snapshot_last_success_at")
            .remove("widget_snapshot_generation")
            .remove("widget_snapshot_trunk_open")
            .putBoolean(WIDGET_AUTH_INVALID, true)
            .apply()
    }

    fun setWidgetBusyCommand(command: String?) {
        if (command == null) {
            prefs.edit().remove("widget_busy_command").remove("widget_busy_time").apply()
        } else {
            prefs.edit()
                .putString("widget_busy_command", command)
                .putLong("widget_busy_time", System.currentTimeMillis())
                .apply()
        }
    }

    fun getWidgetBusyCommand(maxAgeMs: Long = 15_000L): String? {
        val cmd = prefs.getString("widget_busy_command", null) ?: return null
        val time = prefs.getLong("widget_busy_time", 0L)
        if (System.currentTimeMillis() - time > maxAgeMs) {
            setWidgetBusyCommand(null)
            return null
        }
        return cmd
    }

    /** Updates only the locally cached AC state after a confirmed widget command. */
    fun updateWidgetAcState(vin: String, acEnabled: Boolean): Boolean {
        val snapshot = loadWidgetSnapshot(vin) ?: return false
        saveWidgetSnapshot(
            vin = snapshot.vin,
            carType = snapshot.carType,
            range = snapshot.range,
            soc = snapshot.soc,
            fuelSoc = snapshot.fuelSoc,
            updated = snapshot.updated,
            powerType = snapshot.powerType,
            electricRange = snapshot.electricRange,
            fuelRange = snapshot.fuelRange,
            electricTotalRange = snapshot.electricTotalRange,
            fuelTotalRange = snapshot.fuelTotalRange,
            statusLabel = snapshot.statusLabel,
            locked = snapshot.locked,
            acEnabled = acEnabled,
            acTone = snapshot.acTone,
            chargingPower = snapshot.chargingPower,
            chargeState = snapshot.chargeState,
            chargeRemainTime = snapshot.chargeRemainTime,
            chargeSoc = snapshot.chargeSoc,
            capturedAt = snapshot.capturedAt,
            lastSuccessAt = snapshot.lastSuccessAt,
            sessionGeneration = snapshot.sessionGeneration,
            driving = snapshot.driving,
            trunkState = snapshot.trunkState,
            sentryEnabled = snapshot.sentryEnabled,
            windowOpen = snapshot.windowOpen,
            cabinTemperature = snapshot.cabinTemperature
        )
        return true
    }

    fun setOptimisticLock(vin: String, locked: Boolean) {
        if (vin.isBlank()) return
        prefs.edit()
            .putLong(KEY_WIDGET_OPTIMISTIC_LOCK_EPOCH + vin, System.currentTimeMillis())
            .putBoolean(KEY_WIDGET_OPTIMISTIC_LOCK_STATE + vin, locked)
            .apply()
    }

    fun clearOptimisticLock(vin: String) {
        if (vin.isBlank()) return
        prefs.edit()
            .remove(KEY_WIDGET_OPTIMISTIC_LOCK_EPOCH + vin)
            .remove(KEY_WIDGET_OPTIMISTIC_LOCK_STATE + vin)
            .apply()
    }

    /**
     * Resolves the effective lock state considering the optimistic lock protection window (15s).
     * If the cloud telemetry already matches the optimistic target, the protection is cleared immediately.
     */
    fun resolveEffectiveLock(vin: String, telemetryLocked: Boolean?): Boolean? {
        if (vin.isBlank()) return telemetryLocked
        val epoch = prefs.getLong(KEY_WIDGET_OPTIMISTIC_LOCK_EPOCH + vin, 0L)
        val now = System.currentTimeMillis()
        val protected = now - epoch in 0..WIDGET_LOCK_PROTECTION_WINDOW_MS
        if (!protected) {
            clearOptimisticLock(vin)
            return telemetryLocked
        }
        val optimisticState = prefs.getBoolean(KEY_WIDGET_OPTIMISTIC_LOCK_STATE + vin, false)
        if (telemetryLocked == optimisticState) {
            clearOptimisticLock(vin)
            return telemetryLocked
        }
        return optimisticState
    }

    /** Updates only the locally cached lock state after a confirmed lock/unlock command. */
    fun updateWidgetLockState(vin: String, locked: Boolean): Boolean {
        if (vin.isBlank()) return false
        setOptimisticLock(vin, locked)
        val snapshot = loadWidgetSnapshot(vin) ?: return false
        saveWidgetSnapshot(
            vin = snapshot.vin,
            carType = snapshot.carType,
            range = snapshot.range,
            soc = snapshot.soc,
            fuelSoc = snapshot.fuelSoc,
            updated = snapshot.updated,
            powerType = snapshot.powerType,
            electricRange = snapshot.electricRange,
            fuelRange = snapshot.fuelRange,
            electricTotalRange = snapshot.electricTotalRange,
            fuelTotalRange = snapshot.fuelTotalRange,
            statusLabel = snapshot.statusLabel,
            locked = locked,
            acEnabled = snapshot.acEnabled,
            acTone = snapshot.acTone,
            chargingPower = snapshot.chargingPower,
            chargeState = snapshot.chargeState,
            chargeRemainTime = snapshot.chargeRemainTime,
            chargeSoc = snapshot.chargeSoc,
            capturedAt = snapshot.capturedAt,
            lastSuccessAt = snapshot.lastSuccessAt,
            sessionGeneration = snapshot.sessionGeneration,
            driving = snapshot.driving,
            trunkState = snapshot.trunkState,
            sentryEnabled = snapshot.sentryEnabled,
            windowOpen = snapshot.windowOpen,
            cabinTemperature = snapshot.cabinTemperature
        )
        return true
    }

    /** Updates the complete widget snapshot after a confirmed trunk command. */
    fun updateWidgetTrunkState(vin: String, trunkState: TrunkState): Boolean {
        val snapshot = loadWidgetSnapshot(vin) ?: return false
        saveWidgetSnapshot(
            vin = snapshot.vin,
            carType = snapshot.carType,
            range = snapshot.range,
            soc = snapshot.soc,
            fuelSoc = snapshot.fuelSoc,
            updated = snapshot.updated,
            powerType = snapshot.powerType,
            electricRange = snapshot.electricRange,
            fuelRange = snapshot.fuelRange,
            electricTotalRange = snapshot.electricTotalRange,
            fuelTotalRange = snapshot.fuelTotalRange,
            statusLabel = snapshot.statusLabel,
            locked = snapshot.locked,
            acEnabled = snapshot.acEnabled,
            chargingPower = snapshot.chargingPower,
            chargeState = snapshot.chargeState,
            chargeRemainTime = snapshot.chargeRemainTime,
            chargeSoc = snapshot.chargeSoc,
            capturedAt = snapshot.capturedAt,
            lastSuccessAt = snapshot.lastSuccessAt,
            sessionGeneration = snapshot.sessionGeneration,
            driving = snapshot.driving,
            trunkState = trunkState,
            sentryEnabled = snapshot.sentryEnabled,
            windowOpen = snapshot.windowOpen
        )
        return true
    }

    /** Updates only the locally cached window state after a confirmed window command. */
    fun updateWidgetWindowState(vin: String, windowOpen: Boolean): Boolean {
        val snapshot = loadWidgetSnapshot(vin) ?: return false
        saveWidgetSnapshot(
            vin = snapshot.vin,
            carType = snapshot.carType,
            range = snapshot.range,
            soc = snapshot.soc,
            fuelSoc = snapshot.fuelSoc,
            updated = snapshot.updated,
            powerType = snapshot.powerType,
            electricRange = snapshot.electricRange,
            fuelRange = snapshot.fuelRange,
            electricTotalRange = snapshot.electricTotalRange,
            fuelTotalRange = snapshot.fuelTotalRange,
            statusLabel = snapshot.statusLabel,
            locked = snapshot.locked,
            acEnabled = snapshot.acEnabled,
            chargingPower = snapshot.chargingPower,
            chargeState = snapshot.chargeState,
            chargeRemainTime = snapshot.chargeRemainTime,
            chargeSoc = snapshot.chargeSoc,
            capturedAt = snapshot.capturedAt,
            lastSuccessAt = snapshot.lastSuccessAt,
            sessionGeneration = snapshot.sessionGeneration,
            driving = snapshot.driving,
            trunkState = snapshot.trunkState,
            sentryEnabled = snapshot.sentryEnabled,
            windowOpen = windowOpen
        )
        return true
    }

    /** 保存车窗最后一次目标开度百分比 (如半开50%、微开15%、全关0%)，保障应用重启冷启动状态一致性 */
    fun saveLastTargetWindowPercent(vin: String, percent: Int) {
        if (vin.isBlank()) return
        prefs.edit().putInt("last_target_window_percent_$vin", percent).apply()
    }

    fun loadLastTargetWindowPercent(vin: String): Int? {
        if (vin.isBlank() || !prefs.contains("last_target_window_percent_$vin")) return null
        return prefs.getInt("last_target_window_percent_$vin", 0)
    }

    /** Avoids re-enqueuing a sync when a launcher echoes our own widget render as an update broadcast. */
    fun suppressWidgetSyncFor(durationMillis: Long) {
        prefs.edit()
            .putLong(WIDGET_SYNC_SUPPRESSED_UNTIL, System.currentTimeMillis() + durationMillis)
            .apply()
    }

    fun isWidgetSyncSuppressed(): Boolean =
        System.currentTimeMillis() < prefs.getLong(WIDGET_SYNC_SUPPRESSED_UNTIL, 0L)

    /** Charging notifications are always enabled; the preference remains readable for migration. */
    fun loadChargeNotificationsEnabled(): Boolean = true

    /** Parking anomaly notifications are always enabled; the preference remains readable for migration. */
    fun loadParkingAnomalyNotificationsEnabled(): Boolean = true

    fun loadAppearanceMode(): AppearanceMode =
        AppearanceMode.fromPreference(appPrefs.getString(APPEARANCE_MODE, null))

    fun saveAppearanceMode(mode: AppearanceMode) {
        appPrefs.edit().putString(APPEARANCE_MODE, mode.name).apply()
    }

    fun loadCustomAmapWebKey(): String? =
        appPrefs.getString(CUSTOM_AMAP_WEB_KEY, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun saveCustomAmapWebKey(key: String?) {
        val clean = key?.trim().orEmpty()
        if (clean.isEmpty()) {
            appPrefs.edit().remove(CUSTOM_AMAP_WEB_KEY).apply()
        } else {
            appPrefs.edit().putString(CUSTOM_AMAP_WEB_KEY, clean).apply()
        }
    }

    fun loadBluetoothKeyFeatureEnabled(): Boolean =
        appPrefs.getBoolean(BLUETOOTH_KEY_FEATURE_ENABLED, false)

    fun saveBluetoothKeyFeatureEnabled(enabled: Boolean) {
        appPrefs.edit().putBoolean(BLUETOOTH_KEY_FEATURE_ENABLED, enabled).apply()
    }

    fun loadPowerPagerAutoPlayEnabled(): Boolean =
        appPrefs.getBoolean(POWER_PAGER_AUTO_PLAY_ENABLED, false)

    fun savePowerPagerAutoPlayEnabled(enabled: Boolean) {
        appPrefs.edit().putBoolean(POWER_PAGER_AUTO_PLAY_ENABLED, enabled).apply()
    }

    fun loadQuickCommandOrder(vin: String): List<String>? =
        vin.trim().takeIf { it.isNotEmpty() }
            ?.let { appPrefs.getString(quickCommandOrderKey(it), null) }
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.takeIf { it.isNotEmpty() }

    fun saveQuickCommandOrder(vin: String, order: List<String>) {
        val normalizedVin = vin.trim()
        if (normalizedVin.isEmpty()) return
        appPrefs.edit()
            .putString(quickCommandOrderKey(normalizedVin), order.joinToString(","))
            .apply()
    }

    fun clearQuickCommandOrder(vin: String) {
        val normalizedVin = vin.trim()
        if (normalizedVin.isEmpty()) return
        appPrefs.edit().remove(quickCommandOrderKey(normalizedVin)).apply()
    }

    fun loadWidget4x2Actions(): List<String> {
        val raw = appPrefs.getString(WIDGET_4X2_ACTIONS, null)
        val list = raw?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
        return Widget4x2ActionPolicy.resolve(list)
    }

    fun saveWidget4x2Actions(actions: List<String>) {
        val resolved = Widget4x2ActionPolicy.resolve(actions)
        appPrefs.edit()
            .putString(WIDGET_4X2_ACTIONS, resolved.joinToString(","))
            .apply()
    }

    /**
     * Records the newest public version that the user has already handled in the
     * update prompt. It intentionally lives in app preferences and survives logout.
     */
    fun loadHandledUpdateVersion(): String? =
        appPrefs.getString(HANDLED_UPDATE_VERSION, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun saveHandledUpdateVersion(version: String) {
        val normalized = version.trim()
        if (normalized.isEmpty()) return
        appPrefs.edit().putString(HANDLED_UPDATE_VERSION, normalized).apply()
    }

    /** Last observed charge state, isolated by vehicle so a switch cannot create a false transition. */
    fun loadLastChargeState(vin: String): Int? =
        vin.takeIf { it.isNotBlank() }?.let { prefs.getString(lastChargeStateKey(it), null)?.toIntOrNull() }

    fun saveLastChargeState(vin: String, state: Int?) {
        if (vin.isBlank()) return
        prefs.edit().apply {
            if (state == null) remove(lastChargeStateKey(vin)) else putString(lastChargeStateKey(vin), state.toString())
        }.apply()
    }

    private fun lastChargeStateKey(vin: String): String = "${LAST_CHARGE_STATE}_$vin"

    fun loadVehicleBluetoothMac(vin: String): String? {
        val safeVin = vin.replace(Regex("[^A-Za-z0-9]"), "_")
        return appPrefs.getString("vehicle_bt_mac_$safeVin", null)?.takeIf { it.isNotBlank() }
    }

    fun saveVehicleBluetoothMac(vin: String, mac: String) {
        val safeVin = vin.replace(Regex("[^A-Za-z0-9]"), "_")
        val clean = mac.trim().uppercase()
        if (clean.isNotBlank()) {
            appPrefs.edit().putString("vehicle_bt_mac_$safeVin", clean).apply()
        }
    }

    fun loadSelectedThemeId(vin: String): String? {
        val safeVin = vin.replace(Regex("[^A-Za-z0-9]"), "_")
        val perVin = if (safeVin.isNotBlank()) {
            appPrefs.getString("$SELECTED_THEME_ID_PREFIX$safeVin", null)?.takeIf { it.isNotBlank() }
        } else null
        return perVin ?: appPrefs.getString(SELECTED_THEME_ID_GLOBAL, null)?.takeIf { it.isNotBlank() }
    }

    fun saveSelectedThemeId(vin: String, themeId: String?) {
        val safeVin = vin.replace(Regex("[^A-Za-z0-9]"), "_")
        val editor = appPrefs.edit()
        if (themeId.isNullOrBlank()) {
            if (safeVin.isNotBlank()) editor.remove("$SELECTED_THEME_ID_PREFIX$safeVin")
            editor.remove(SELECTED_THEME_ID_GLOBAL)
        } else {
            val clean = themeId.trim()
            if (safeVin.isNotBlank()) editor.putString("$SELECTED_THEME_ID_PREFIX$safeVin", clean)
            editor.putString(SELECTED_THEME_ID_GLOBAL, clean)
        }
        editor.commit()
    }

    companion object {
        const val SELECTED_THEME_ID_PREFIX = "selected_theme_id_"
        const val SELECTED_THEME_ID_GLOBAL = "selected_theme_id_global"
        val WIDGET_OPACITY_OPTIONS = listOf(100, 75, 50, 25)
        const val WIDGET_OPACITY_OPAQUE = 100
        const val WIDGET_OPACITY = "widget_opacity"
        const val WIDGET_BG_STYLE_MICROCRYSTAL = 0
        const val WIDGET_BG_STYLE_LANDSCAPE = 1
        const val WIDGET_BG_STYLE_DEFAULT = WIDGET_BG_STYLE_LANDSCAPE
        const val WIDGET_BACKGROUND_STYLE = "widget_background_style"
        const val SESSION_GENERATION = "session_generation"
        const val QUICK_COMMAND_ORDER_PREFIX = "quick_command_order_"
        const val HANDLED_UPDATE_VERSION = "handled_update_version"
        const val APPEARANCE_MODE = "appearance_mode"
        const val CUSTOM_AMAP_WEB_KEY = "custom_amap_web_key"
        const val BLUETOOTH_KEY_FEATURE_ENABLED = "bluetooth_key_feature_enabled"
        const val WIDGET_SENSITIVE_ACTION_VERIFICATION_ENABLED =
            "widget_sensitive_action_verification_enabled"
        const val LAST_CHARGE_STATE = "last_charge_state"

        fun quickCommandOrderKey(vin: String): String = QUICK_COMMAND_ORDER_PREFIX + vin
        const val WIDGET_SYNC_SUPPRESSED_UNTIL = "widget_sync_suppressed_until"
        const val WIDGET_AUTH_INVALID = "widget_auth_invalid"
        const val POWER_PAGER_AUTO_PLAY_ENABLED = "power_pager_auto_play_enabled"
        const val WIDGET_4X2_ACTIONS = "widget_4x2_actions"
        const val WIDGET_LOCK_PROTECTION_WINDOW_MS = 15_000L
        const val KEY_WIDGET_OPTIMISTIC_LOCK_EPOCH = "widget_optimistic_lock_epoch_"
        const val KEY_WIDGET_OPTIMISTIC_LOCK_STATE = "widget_optimistic_lock_state_"
        val SESSION_LOCK = Any()
    }
}
