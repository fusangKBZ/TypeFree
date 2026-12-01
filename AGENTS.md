# TypeNeo (TypeFree Fork) 长期协作与架构规范

本仓为 TypeNeo（fork：`fusangKBZ/TypeFree`，`origin` 指向本 fork，`upstream` 指向 `dengxuezhao/TypeFree`）。所有面向本仓的迭代与修改须严格遵守以下长期约束。

## 1. 架构质量红线与契约

- **`KeyboardScreen.kt <= 650` 行**
  - 由单测 [`V350PureHelpWriteAndAskAiTest.kt`](app/src/test/java/com/typefree/ime/v350/V350PureHelpWriteAndAskAiTest.kt) 中的 `architectureRedline_keyboardScreenLineCountStrictlyBounded` 强制校验（同时校验 `AskAiCardPanel.kt` 等独立面板存在且非空）。
  - 新增面板、条带或复杂状态编排须下沉至 `ime/panels/`、`ime/chrome/`、`ime/candidates/` 等独立模块，禁止继续向 `KeyboardScreen.kt` 堆叠代码。
- **保持 `TopBarSlotPolicy` 旧签名与既有单测契约**
  - `TopBarSlotPolicy` 的既有方法签名（如 `resolveLeftSlots`、`shouldShowTopBarAskAiPill`、`shouldShowTopBarHelpWritePill`、`resolveQwertyBarLayout`、`resolveQwertyMiddleAiPills`）受 v310/v320/v340/v350 回归单测保护。
  - 扩展能力时优先使用默认值参数或新增重载/函数，禁止破坏既有签名与行为契约。
- **`RimeBridge` 交互方法禁止阻塞主线程（进程级非阻塞锁 + C++ `try_to_lock` + 单例防绕过）**
  - 证据：[`RimeBridge.kt`](rime/src/main/java/com/typefree/rime/RimeBridge.kt)、[`rime_jni.cpp`](rime/src/main/cpp/rime_jni.cpp)、[`TypingController.kt`](app/src/main/java/com/typefree/ime/ime/TypingController.kt)、[`RimeBridgeNonBlockingTest.kt`](app/src/test/java/com/typefree/ime/ime/RimeBridgeNonBlockingTest.kt)。
  - `RimeBridge` 必须共用进程级 `processNativeLock` + `tryLock()`，且 `rime_jni.cpp` 所有交互型 JNI 入口须用 `std::unique_lock(..., std::try_to_lock)` 非阻塞返回；热重载须同目录复用免重 `finalize()`，并在锁内先 `nativeDestroySessions()` 再删编译产物；禁止 `TypingController` 等模块在生产路径私自实例化第二个 `RimeBridge`。

## 2. 产品边界与已否决做法（非目标）

- **不恢复**独立语音页与应用内更新检测入口。
- **不添加**平台私有表情短码（如知乎/百度/微信短码），表情面板仅维护通用 Unicode。
- **不将**「问 AI」等入口放进拼音悬空栏（会导致出现时机错位并挤占选音空间）；AI 入口保持在顶栏与联想条按需浮现。
- **剪贴板三仓单向解耦**：保持三仓正向同步、重复制收录、📌 取消置顶与手动录入能力；在「常用 / 提取」仓中删除条目时，**禁止**反向删除「全部」仓中的原始记录。
- **默认关闭轻触按键浮窗**（保持既有一次性迁移逻辑，不回退为默认开启）。

## 3. 仓库卫生与禁止提交项

CI（[`.github/workflows/ci.yml`](.github/workflows/ci.yml) `hygiene-and-core`）强制拦截以下文件，严禁纳入 Git 跟踪：

- 签名与密钥：`*.jks`、`*.keystore`、`keystore.properties`
- 构建与二进制产物：`*.apk`、`*.aar`、`release/*.apk`
- 私有与专有码表资产：`local_private/**`、`app/src/xiaohe/assets/rime/**`、`*.table.bin`、`*.prism.bin`、`*.reverse.bin`、`*.brief.idx`

## 4. 验证、GitHub CLI 与发布验收

- **`gh` 仓库目标**：所有 `gh` 命令必须显式携带 `-R fusangKBZ/TypeFree`，避免误指向 `upstream`。
- **本地单测**：配置 `JAVA_HOME`（JDK 17）与 `ANDROID_HOME` 后运行：
  ```powershell
  .\gradlew.bat :core:test :app:testStandardDebugUnitTest
  ```
  注：Windows 本地跳过 2 项原生动态库测试属于已知预期行为。
- **云端 CI 与 APK 验签**：
  - 推送 `main` 或 `feat/**` 后，如需手动触发构建：
    ```powershell
    gh workflow run ci.yml -R fusangKBZ/TypeFree --ref main
    ```
  - 下载产物覆盖落地到 `../apk/TypeNeo-standard-debug.apk` 后，必须执行 `apksigner verify --print-certs` 校验签名 SHA-256 为：
    ```text
    77e9e28f1a506b138e2a0d31f8e4cdf083efa298cd349a13c512d4f011edbc83
    ```
    确保真机可直接覆盖安装。
