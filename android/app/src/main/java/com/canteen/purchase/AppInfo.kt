package com.canteen.purchase

/**
 * 客户端版本与提交幂等标识常量。
 * 版本号与 app/build.gradle.kts 的 versionName / versionCode 保持一致；
 * 新单提交时随载荷带给服务端，用于识别来源版本与幂等去重，不改动 Room 表结构。
 */
object AppInfo {
    const val CLIENT_VERSION_NAME: String = "1.11.0"
    const val CLIENT_VERSION_CODE: Int = 22
}
