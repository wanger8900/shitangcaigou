# 食堂采购（联网试用版 R1，008～010）

第二阶段整阶段返工 R1 的安卓工程：Kotlin + Jetpack Compose + Room。保留第一阶段离线采购、复称更正、照片与强制水印能力，并在 R1 中补齐账号归属隔离、周末周确认、前台自动续传/退避重试与管理员只读限制。

## 环境

- JDK 17（本次使用 Microsoft OpenJDK 17.0.21.1）
- Android SDK：Platform 35、Build-Tools 35.0.0（另有 34.0.0 被 Gradle 自动使用）
- Gradle 8.9（已附 `gradlew` / `gradlew.bat`，Wrapper 使用腾讯云镜像下载 Gradle）
- 依赖：AGP 8.7.3、Kotlin 2.0.21、Compose BOM 2024.12.01、Room 2.6.1、KSP 2.0.21-1.0.28、ExifInterface 1.3.7、coroutines 1.9.0、UIAutomator 2.3.0（仅测试）

## 构建与测试

在 `android/` 目录、设置好 `JAVA_HOME` 与 `ANDROID_HOME` 后执行：

```powershell
.\gradlew.bat --no-daemon --console=plain clean testDebugUnitTest assembleDebug assembleDebugAndroidTest
```

若 Gradle Wrapper 镜像不可用，可在 `gradle/wrapper/gradle-wrapper.properties` 中改回 `https://services.gradle.org/distributions/gradle-8.9-bin.zip`。

- 调试 APK 输出：`app/build/outputs/apk/debug/app-debug.apk`（包名 `com.canteen.purchase`，R1 版本 `versionCode 3` / `versionName 1.2.0`，minSdk 26，targetSdk 35）
- 测试 APK 输出：`app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`
- JVM 单元测试：21 项（`PurchaseCalculatorTest` 15 项 + `SyncPayloadsTest` 6 项）

联网试用版只允许在开发调试配置下连接本机回环地址（模拟器通过 `http://10.0.2.2:<端口>` 访问宿主机 `127.0.0.1` 服务）；正式构建不放宽明文传输。Room 数据库版本为 3，保留 1→2→3 迁移，不清空旧账与照片。

## 仪器测试准备

按测试注释准备隔离数据；涉及联网场景时，先在项目根用隔离数据目录启动本机服务：

```powershell
.\.venv\Scripts\python.exe stage2_local_server.py --data-dir "$env:TEMP\canteen-stage2-trial" --seed-test-users --port 18765
```

虚构测试账号：`buyer_a / BuyerA-pass-123`、`buyer_b / BuyerB-pass-456`、`admin_a / AdminA-pass-789`。安卓模拟器使用 `http://10.0.2.2:<端口>` 访问；R1 六场景联调经 `flaky_proxy.py` 在模拟器侧使用 `18766` 端口转发到 `18765`。

```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear com.canteen.purchase
adb shell am instrument -w -e syncServerUrl http://10.0.2.2:18766 `
  -e class com.canteen.purchase.Stage2SyncInstrumentedTest#phase1SeedOfflineOrderAndEvidence `
  com.canteen.purchase.test/androidx.test.runner.AndroidJUnitRunner
```

- `PhotoCaptureUiTest` 需要先把虚构付款截图作为最新图片放到模拟器相册并触发媒体扫描；`PersistedReopenUiTest` 必须在 `PhotoCaptureUiTest` 之后、`adb shell am force-stop com.canteen.purchase` 之后运行，且不能清空应用数据。
- `Stage2R1OwnershipSwitchUiTest` 与 `Stage2R1OwnershipReopenUiTest` 需使用同一服务/数据目录连续运行，中间只执行 `am force-stop`，不清数据。
- 详细命令、结果、截图和未验事项见 `../第二阶段R1交付/第二阶段说明.md` 与 `../第二阶段R1交付/测试记录.md`。

## 目录

- `app/src/main/java/com/canteen/purchase/calc/`：金额与重量计算（`BigDecimal` 逐项四舍五入到分）、表单校验、同步载荷编码、时间与水印文字
- `app/src/main/java/com/canteen/purchase/data/`：Room 实体（v3 新增 `ownerUsername`、`retryable`）、DAO、迁移、仓库（归属可见性、认领、草稿、只追加复称、照片记录）
- `app/src/main/java/com/canteen/purchase/media/`：相机临时文件、原图与水印副本存储、强制水印绘制
- `app/src/main/java/com/canteen/purchase/sync/`：登录会话、持久同步队列、前台自动同步、网络回调、指数退避、409/4xx 分类、周状态/确认硬保护
- `app/src/main/java/com/canteen/purchase/ui/`：首页、新增/草稿编辑、待复称、记录查询、详情（复称、凭证、水印预览）、账号与同步（周确认、认领、管理员只读提示）
- `app/src/androidTest/`：Room 仪器测试、Compose 端到端界面、真实相机/相册水印、旧 10 项回归、六阶段真实联调、R1 自动续传/周确认/归属/报销/断网恢复、覆盖升级测试

所有示例账号、商家、物品与金额均为虚构测试数据；不接公网、不使用真实凭证。