# 开发工具（豆包自用，不进交付包）

用来把每轮交付前反复做的「复核 / 测试 / 清单 / 打包前检查」收成两条命令。  
只读项目源码和交付目录；不改源码、设计稿、原始证据、互通桥程序与配置。

| 文件 | 作用 |
|---|---|
| `deliver_check.py` | 一条命令的交付复核：依赖检查 + 后端全量测试 + 业务复验 + 日志扫描 + 交付卫生 + SHA-256 清单（含与上轮差异）+ 源码快照一致性 + 自检报告 |
| `android_lab.ps1` | 安卓实验台：同步源码→临时工程、编译、JVM 单测、安装、起隔离服务、跑指定仪器测试、拉截图 |
| `耗时分析-20261227.md` | 这轮耗时盘点与依据（桥日志 + 上一会话轨迹统计） |
| `耗时记录.jsonl` | `deliver_check.py` 每次运行自动追加的耗时记录 |

## 一、交付前复核：deliver_check.py

在项目根目录执行（`项目根目录`）：

```powershell
.\.venv\Scripts\python.exe .\开发工具\deliver_check.py `
  --delivery 采购录入返工R1交付 `
  --prev 采购录入改版交付 `
  --biz-script "上轮交付\证据\业务复验\业务复验.py" `
  --write-manifest
```

常用参数：

| 参数 | 说明 |
|---|---|
| `--delivery <目录>` | 本轮交付目录（相对项目根或绝对路径） |
| `--prev <目录>` | 上一轮交付目录，用它的 `SHA-256清单.txt` 对比出 新增/修改/删除 |
| `--biz-script <py>` | 可选；复制到 `交付\证据\业务复验\` 下运行并留 `业务复验.log` |
| `--skip-backend` | 跳过 pip check 与后端全量 unittest（只做静态检查，约 1 秒） |
| `--write-manifest` | 生成/刷新 `交付\SHA-256清单.txt`（格式与原清单一致，已核对 428 条逐条相同） |
| `--out <目录>` | 报告输出位置，默认 `交付\证据`；检查别人的旧交付时请指到临时目录，避免改动旧交付 |
| `--no-timing-log` | 不往 `耗时记录.jsonl` 追加 |
| `--timeout 1800` | 后端全量测试超时（秒） |

产出（默认写进 `交付\证据\`）：

- `自检报告.md` / `自检报告.json`：结论（FAIL/WARN 数）、测试与日志扫描表、交付目录构成、卫生项、清单与上轮差异、快照一致性、问题清单、**回填摘要草稿**（自动生成，需人工核对）。
- 测试日志：`证据\测试日志\Python依赖检查.log`、`证据\测试日志\后端全量测试.log`、`证据\业务复验\业务复验.log`。

判定规则（摘要）：

- `FAIL`（退出码 1）：后端全量未通过/超时、pip check 失败、业务复验脚本非 0 退出、任一测试日志判定失败（`FAILED`、`FAILURES!!!`、`BUILD FAILED`、`INSTRUMENTATION_FAILED`、进程崩溃、空日志）、交付目录含 `.env/.pem/.key`、源码快照与工作区哈希不一致。
- `WARN`：临时/缓存文件、非隔离目录数据库、文本含本机用户路径 `C:\Users\用户名`、必备项缺失（交付说明、清单、源码快照、截图、APK）、工作区源码未进快照。
- 日志扫描识别的类型：`unittest`（Ran N tests in Xs + OK）、`instrumented`（OK (n test)）、`gradle`（BUILD SUCCESSFUL/FAILED）、`pip`、`web`（WEB_E2E_OK / READBACK_OK）、其它（有失败标记判 FAIL，有 Traceback/AssertionError 判 WARN）。

## 二、安卓流水线：android_lab.ps1

默认使用 `%TEMP%\canteen-android`（与本机既有临时工程、工具链、AVD 共用）；`-Lab <目录>` 可换到别的临时目录做试验，不碰正在用的实验台。

```powershell
# 看路径、adb 设备
pwsh -NoProfile -File .\开发工具\android_lab.ps1 env

# 同步仓库 android/ 源码到临时工程，冷/增量编译 + JVM 单测（+ -Clean 洁净构建）
pwsh -NoProfile -File .\开发工具\android_lab.ps1 build -Unit -Clean -Log "交付X\证据\测试日志\安卓洁净构建与JVM单测.log"

# 只跑 JVM 单测并汇总 XML 用例数
pwsh -NoProfile -File .\开发工具\android_lab.ps1 unit -Log "交付X\证据\测试日志\x.log"

# 装包（默认用刚编出来的 debug 主包 + 测试包；-Reinstall 先卸载；自动关动画）
pwsh -NoProfile -File .\开发工具\android_lab.ps1 install

# 跑仪器测试：-Class 可给短名或全限定名、可带 #方法，可多个（逗号分隔）
#   -FreshServer：先停掉本端口旧服务，用全新隔离数据目录起 stage2_local_server.py，并自动带 syncServerUrl=http://10.0.2.2:<Port>
#   -Clear：跑之前 pm clear com.canteen.purchase
pwsh -NoProfile -File .\开发工具\android_lab.ps1 instrument -Class ReworkR1UiTest -Log "交付X\证据\测试日志\安卓返工UI.log"
pwsh -NoProfile -File .\开发工具\android_lab.ps1 instrument -Class Stage2AccountUiTest -FreshServer -Clear -Port 18767 -Log "交付X\证据\测试日志\账号页.log"

# 单独起/停隔离服务；模拟器；拉取应用截图
pwsh -NoProfile -File .\开发工具\android_lab.ps1 serve -Port 18766 [-ServerScript stage2_local_server.py] [-ServerArgs "--seed-test-users"]
pwsh -NoProfile -File .\开发工具\android_lab.ps1 stopserver -Port 18766
pwsh -NoProfile -File .\开发工具\android_lab.ps1 emulator -EmuAction startwait   # start / wait / stop / startwait
pwsh -NoProfile -File .\开发工具\android_lab.ps1 shots -ShotsDest "交付X\截图\安卓实测"
```

说明：

- `serve` / `instrument -FreshServer` 只停“命令行里含 `stage2_local_server` 或 `clock_server` 的监听进程”，端口被别的程序占用时会提示且不动它。
- 仪器测试的通过标记与交付日志一致：含 `OK (n test)` 且无 `FAILURES!!!` / `INSTRUMENTATION_FAILED` / `Process crashed` 才算通过，否则退出码 1 并打印前几行失败堆栈。
- 仪器用例的前置条件（种子数据、上一阶段遗留数据、代理开关等）仍由任务书决定；工具只负责把命令和日志统一。

## 三、一轮交付的推荐顺序

1. 改完代码 → 用 `android_lab.ps1 build -Unit -Log ...`、`instrument ... -Log ...` 跑安卓并把日志直接落到 `交付\证据\测试日志\`。
2. 业务复验脚本放到 `交付\证据\业务复验\` 并适配好，最后统一跑一次：
   `.\.venv\Scripts\python.exe .\开发工具\deliver_check.py --delivery <本轮交付> --prev <上一轮交付> --biz-script <业务复验.py> --write-manifest`
3. 看 `交付\证据\自检报告.md` 的“问题清单”，把 FAIL 清掉、WARN 逐条过一眼，再写交付说明/回填。
