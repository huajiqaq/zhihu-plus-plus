# 开发与维护

## 构建环境

- 使用正式版 Eclipse Temurin JDK 25，`JAVA_HOME` 与 IDE 的 Gradle JDK 指向同一完整安装。
  [Daemon 配置](../gradle/gradle-daemon-jvm.properties)固定主版本 25，不自动下载；Java/Kotlin 工具链及 JVM 字节码目标由[版本目录](../gradle/libs.versions.toml)的 `jvm` 统一为 25。
- Android 仍由 D8/R8 转为 DEX，JDK 升级不改变 `minSdk`，也不表示 Android 提供全部 Java 25 API。
  JVM 桌面运行、JNI 编译和 Compose 打包使用 daemon 所在 JDK；JVM 包携带裁剪后的 Java 25 运行时，用户无需另装 Java。macOS 正式发布使用 Native 应用包。
- 打包另需 Python 3.11+、Git 和可用的上游输入。Android 需项目指定 SDK，Full 另需 NDK 与 Rust；Web 使用 Node.js 24（含 npm），Apple 目标需 macOS 与兼容的 Xcode。
- Compose Multiplatform、Material3、Android BOM 及直接请求版本以版本目录为准，最终解析用目标变体的 `dependencyInsight` 核对，不互换 JetBrains 与 AndroidX 版本号。
  具体工具版本和 CI 参数以[构建工作流](../.github/workflows/other-branches-test.yml)为准。

## 本地入口

在仓库根目录执行；Windows 将 `./gradlew` 换为 `gradlew.bat`，桌面包在对应操作系统上构建。

| 目标 | 入口 |
| --- | --- |
| Android Lite / Full | 分别执行 `./gradlew :app:assembleLiteDebug`、`./gradlew :app:assembleFullDebug`，不得合成一次调用 |
| JVM 桌面应用目录 | `./gradlew :desktopApp:createDistributable`；Windows MSI 输入用 `:desktopApp:createReleaseDistributable -PzhihuUpstreamPatches=true` |
| macOS 原生 Debug 应用 | `./gradlew :macosApp:packageDebugMacosApp` |
| Web / iOS | [Web 启动与分发](../webApp/README.md#启动)、[iOS Xcode 工程与构建](../iosApp/README.md#构建) |

Windows MSI 使用[仓库脚本](../.github/scripts/package-windows-msi.ps1)与 WiX 3，需同版、同系统与架构的官方 JMOD；CI 使用 `jdk+jmods`，普通 `packageMsi` 不代替 per-user 通知注册。
MSIX 的 JNI 工具与签名条件见 [Windows 说明](../desktopApp/windows/README.md)。Linux 用 [AppImage 脚本](../.github/scripts/package-linux-appimage.py)打包 JRE、朗读客户端依赖和许可证，不安装或启动宿主语音服务。
Android 静态协议取证可用 [H.d 字符串解码器](../tools/decode_zhihu_strings.py)：`python -I tools/decode_zhihu_strings.py <完整字面量>`，`--self-test` 运行离线自检；不执行 APK、不读取登录数据，适用版本见脚本。

## Android 变体

`app` 保留 `full` / `lite` flavor，最低 API 27，以 [app 构建脚本](../app/build.gradle.kts)及共享约定为准。编译 SDK 从共享约定继承，当前需 `platforms;android-37.2`；它不改变 targetSdk 或最低系统版本。
Android KMP 每次只编译一套版本专属 actual，从 APK、bundle、install、compile 或单元测试任务名推断版本；Full/Lite 必须分两次 Gradle 调用。
独立 KMP 任务可用 `-PzhihuAndroidVariant=lite` 或 `full`；未指定且任务名不含 flavor 时默认 Lite。非法值、混合任务及属性冲突均报错。
共享 Android 代码放 `androidMain`，专属实现放 `androidFull` / `androidLite`。两种包型均从 `miuixThemeMain` 接入换肤实现。Debug APK 在 `app/build/outputs/apk/<flavor>/debug/`，Release 用相应 `assemble*Release`。

需要更小的分发包时，用 Android SDK Build Tools 的 `zipalign -z -P 16 4 <未签名.apk> <压缩.apk>` 生成副本。用 `zipalign -c -P 16 4 <压缩.apk>` 检查对齐，正式签名放在压缩之后。

## 比较发布包体积

- Android 用相同包型、ABI、签名状态和压缩方式的 Release APK 做对照。APK Analyzer 可定位 `classes*.dex`、`assets/`、`res/` 和 `lib/` 的变化。统计下载大小时取 ZIP 条目的压缩字节数，整包还包含目录、签名和对齐开销。
- 分析 DEX 时，为每个 APK 配对同次 R8 构建的 `mapping.txt`。内联和类合并会改变字节的源码归属。估算某个功能的成本时只改变该功能，再比较两个完整 APK 的字节数。
- iOS 用相同设备架构、包型和签名状态的 Release IPA 对照，分别量宿主可执行文件、随包资源和 IPA 下载大小。符号化使用同次归档的 dSYM。构建入口见 [iOS 构建说明](../iosApp/README.md#构建)。

## 上游补丁维护

优先官方 Maven 和公开 API；只有已确认的必要缺口才从所选官方源码重放最小补丁，HRM 始终使用官方发布构件，不依赖私有 Maven。
提椠来源、固定提交、补丁校验和、原始 PR 与退出条件集中在 [lock](../gradle/upstream-sources.lock.json)，补丁文件位于 `gradle/upstream-patches/`。

### 构建入口

- `assemble…`、`bundle…`、`package…` 等打包入口自动启用补丁。单独运行 `:desktopApp:createReleaseDistributable`，或编译、测试依赖未发布接口的代码时，显式传 `-PzhihuUpstreamPatches=true`。
- 仅在不依赖补丁的普通编译、测试或依赖检查中使用 `-PzhihuUpstreamPatches=false`；Web 不使用提椠，按 [Web 说明](../webApp/README.md#启动)关闭补丁准备。
- 补丁模式通过 `includeBuild` / `dependencySubstitution` 替换 lock 登记的提椠模块。MIUIX 图标的二进制及元数据校验见 [verification-metadata.xml](../gradle/verification-metadata.xml)，依赖报告不代替制品校验。
- [准备程序](../gradle/prepare-upstream-sources.py)从宿主版本目录读取 AGP、Kotlin/Compose 编译器、Compose 插件与库、Material3、backhandler 和 Skiko，适配根插件及宿主消费模块的直接声明，计入输入指纹与来源记录。
  Skiko 必须与所选 Compose 官方制品匹配，不单独强制版本或关闭兼容检查；宿主编译/运行图和 included-build 编译图分别核对。
- 新输入需官方 Haxe 工具链。`ZHIHU_TIQIAN_TOOLCHAIN` 指向本地 JSON，`haxe`、`node` 为可执行文件，Windows 便携版可另传 `neko`。
  `boring`、`reflaxe`、`format`、`formatter` 指向 lock 的 `sources.tiqian-core.generation.tools` 对应干净源码目录（不含 `.git`）。
  程序校验 Haxe 版本、工具摘要与上游 pin，执行官方 `gen kotlin-f32`，保留生产源码、原测试和发布工程。

直接调用可用下列命令（Windows 可用 `python`）；Gradle 构建会提供当前 Gradle。`--offline` 只复用匹配的成功输入。

```bash
python3 -I gradle/prepare-upstream-sources.py --package --gradle '<Gradle 可执行文件>' --tiqian-toolchain '<工具链 JSON>'
```

### 输入与校验

- 源码、工具与生成结果只放 `.gradle/upstream-inputs/`；不提交工具位置文件、上游树、本地 Maven 或缓存，不修改上游或用户的 Git 索引。
- 快照使用 lock 的 `snapshotCommit`；未固定版本解析官方标签或分支并记录实际提交。配方、准备程序、版本及解析提交参与输入指纹，不能借旧输入绕过当前校验。
- APK 的 `assets/upstream-patches.json` 与桌面 JAR 的 `upstream-patches.json` 保存提交、补丁状态、源码树及数学资源的相对路径与摘要，不记录机器路径。
- 复用时校验当前来源记录、打包副本、源码树、字体及元数据；冲突、缺失或摘要不符即失败，不回落本地制品或隐式重建字体。准备程序或 lock 变更后，先成功准备新输入再离线使用。
- 原上游基线测试不替代对齐后消费者的验证，不修改原测试或 golden；应用 Markdown 的[缓存与布局契约](markdown-library-dependency.md#缓存与布局契约)独立保留。

### 补丁增删

1. 在干净上游基线确认缺陷，提交最小上游修复；将同一补丁的基线、校验和、真实来源及退出条件登记到 lock，用 `git apply --check` 核对。
2. 构建适配与功能补丁分开，上游原测试及来源校验保留；验证分工见[负责范围](#负责范围)。
3. 所选正式版本包含修复时升级并移除补丁，核对标签和原测试；工具、网络或接线阻塞如实报告。

## 测试与 CI 职责

- **只保留值得长期回归的测试。** 按实际消费者、失败后果、复发可能、已有覆盖与维护成本取舍，不设永久免删类别，也不按数量清理。
  新增功能、修复 issue 或允许 mock 不自动产生永久测试；不为普通字段、文案或私有实现逐项配测试。
- 可删除低收益用例及冗余断言；低成本的协议、安全与持久化边界用例须逐项评估，确认替代覆盖或明确接受并说明覆盖损失。
- 不因失败删测试、不降低断言阈值，不用合并方法、循环或隐藏套件掩盖职责；运行时校验、权限及业务规则不变。设备与真实账号边界见[协作说明](../CLAUDE.md#构建与验证)。

### 负责范围

| 入口／负责方 | 职责 |
| --- | --- |
| 应用回归 | 少量有明确失败后果的账号、凭据、备份、更新、朗读队列、评论及本地历史消费者；优先 common/JVM，不默认整套设备回归 |
| PC PR | 编译桌面宿主与资源，复用应用 JVM 回归，不重复发布打包 |
| Web PR | 相关改动构建 Wasm 生产目录，检查桥接及删除应用的停写、清理、重入；PR 不部署，Pages 独立手动发布 |
| macOS PR | 原生专属测试与离屏交互，不重复 common-only 套件，不额外链接无人运行的宿主 |
| Full/Rust/JNI | 相关源码、依赖或构建变更才触发，验证选定跨语言边界 |
| 上游维护者 | 完整库套件、生成器、probe、字体工具及跨平台矩阵；应用 CI 不复制这套维护工作 |
| 本项目补丁作者 | 定向运行相关上游原用例和应用消费者，交付真实结果，不修改 golden 或放宽断言 |
| Nightly／正式发布 | 产物、资源、签名及调试隔离，不重复格式检查或整套应用回归 |

### 执行与门禁

- 触发规则、平台版本及任务以 [PR 工作流](../.github/workflows/pr.yml)为准。聚合门禁保留 `android-instrument-tests` / `Mock Instrumented Tests` 名称以兼容分支保护，汇总所选检查，不运行应用设备测试。
- 仅改工作流列为文档的路径时跳过重检查；可识别的平台专属改动只运行相关检查，其他路径按完整应用检查处理。格式检查与 APK 构建复用任务环境，无测试模块不启动空任务。
- 门禁只接受选定任务成功、未选任务跳过；分类失败、缺报告、零用例或实际失败不能放行。系统故障与产品失败分别报告，不用自动关窗、忽略失败或重试掩盖。
- Build Check 的 macOS 原生及 iOS 入口在编译成功后保存缓存，不与后续签验或归档校验绑定；编译失败或取消不保存当轮缓存。缓存不代表产物通过，后续校验失败仍阻止制品发布。
- 消费者及来源校验不覆盖上游全部模块；普通 PR 不覆盖仅在 Release 打包或优化时出现的问题，未纳入回归的行为需定向验收。
- PR 保留 Web 边界检查和显式选择的 [iOS Simulator 验收](../iosApp/README.md#手动构建与-ci-验收)，不被纯构建替代；iOS 设备 Release 的归档验收统一在打包流程执行。

### Kotlin 格式检查

修改 Kotlin 源码或 Gradle Kotlin DSL 后，在仓库根目录运行与 PR 相同的 `ktlintCheck`。发现格式问题时，只对报告指出的模块运行 `ktlintFormat`，检查差异并复跑 `ktlintCheck` 再推送。格式化未能修正的规则按报告位置手动处理，不关闭规则或跳过检查。

```bash
./gradlew ktlintCheck
./gradlew :shared-ui-base:ktlintFormat  # 示例：只格式化报错的模块
```

Windows 可用 `gradlew.bat`。在没有独立格式任务的模块，不要猜测任务名，以根项目的 `ktlintCheck` 和 PR 工作流为准。

### 手动构建与打包

Actions → **Build Check** → **Run workflow** 默认构建 Android Lite；仅构建、检查归档并上传 Actions 制品，不执行回归、启动应用或部署服务。需要全平台产物时显式选择 `all`。完整选项、命令及工具参数见[工作流](../.github/workflows/other-branches-test.yml)。

| 目标族 | 选择与区别 |
| --- | --- |
| 全部 | `all` 覆盖下列所有平台、iOS 两种包型及 AIGC 源码检查 |
| Android | `lite` / `full`：对应 Debug APK |
| JVM 桌面 | `linux`：x64 AppImage（`desktop` 为兼容入口）；`windows`：x64 Release 目录、per-user MSI 与 unsigned MSIX |
| Apple 原生 | `macos`：arm64 原生 Debug 归档；`ios` / `ios-device`：设备 Full/Lite arm64 Release unsigned IPA |
| iOS 单包型 | `ios-device-full` / `ios-device-lite`；只检查设备归档，不执行 XCTest |
| Web / 服务 | `web`：完整 Wasm 生产静态目录及资源检查；`aigc-server`：锁定依赖的 `cargo check`，不测试或部署 |

macOS CI 只打包 Native；JVM macOS 仍可本地构建，不另设 CI 打包任务。iOS Simulator 的 Full 实际测试由 PR 手动验收执行，不另打包 Full/Lite 模拟器归档；Lite 设备交付校验保留，但不覆盖 Lite 模拟器专属问题。

Build Check 的 iOS IPA Full/Lite 串行，PR 的 macOS Debug/Release 也串行；PR 回归与 Build Check 打包职责不同，按需选择，不重复启动全量运行。runner 容量不足时优先重跑受阻任务，不把未运行记为通过。

这些入口不发布 Release、Pages 或后端，也不取消 PR 已选行为检查。用户明确要求不回归时只选纯构建入口，记录“未执行回归”，不修改门禁或将未执行记为通过。
unsigned MSIX / IPA 仍需适当签名才能安装，macOS ad-hoc 签名不等于公证；Web 须上传[完整静态资源](../webApp/README.md#生产构建与-github-pages)。
文件存在、归档检查或构建成功不能证明启动、通知、录音、导出或账号写入可用；运行中任务标为“构建中”，不得预报成功。

### 清理与验证

清理前备份，读清断言和调用方；删除后同步清理独占 helper、资源、依赖及 CI 引用，仍有消费者的 helper 与必要契约文档不随目录一刀切删除。
保留许可证、来源及必要协议说明，不留下统计快照、个人路径、历史进度或修复故事。
按改动选最小检查：纯删除核对引用、diff 和必要编译，修改驱动或 CI 判断才定向验证；不默认全量、多变体、多设备重跑，不为删测试新建框架。
作者解释保留价值及覆盖损失，评审者核对重复和成本，CI 只执行已选检查；实际页面验收不等于新增永久用例，编译成功和旧报告不代替本次行为通过。
