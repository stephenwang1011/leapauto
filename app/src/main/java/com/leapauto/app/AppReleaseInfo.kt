package com.leapauto.app

object AppReleaseInfo {
    val currentVersion: String
        get() = BuildConfig.VERSION_NAME

    // Update this text together with apkVersionName before each delivery package.
    const val currentReleaseNotes =
        "1. 修复行驶记录中途驻车后把上一趟停车时间误记为下一趟出发时间的问题，驻车期间自动推进基线时间并在挂挡起步时锚定真实出发时刻\n2. 未捕获精确出发时刻的行程（含已保存的历史异常记录）诚实降级展示为“到达时间”，避免出现失真均速"
}
