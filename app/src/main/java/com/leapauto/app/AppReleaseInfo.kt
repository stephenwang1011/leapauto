package com.leapauto.app

object AppReleaseInfo {
    val currentVersion: String
        get() = BuildConfig.VERSION_NAME

    // Update this text together with apkVersionName before each delivery package.
    const val currentReleaseNotes =
        "1. 行驶记录月份下新增按每日日期二级归类折叠，默认收纳历史日期并自动展开当天行程\n2. 优化设置页「电池电费配置」卡片与选项文案，明确家充单价与快充单价区分说明\n3. 支持设置页家充单价与充电记录慢充默认单价双向同步，充电记录默认读取设置家充单价并优先保留单笔自定义单价"
}
