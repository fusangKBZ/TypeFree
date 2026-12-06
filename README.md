# TypeNeo

<p align="center">
  <img src="docs/logo.svg" width="108" height="108" alt="TypeNeo Logo" />
</p>

<p align="center">
  <b>面向现代中文高效输入的 Android 原生「14 键小鹤双拼 + 端侧 NEON 神经束搜索 + librime + 离线/BYOK AI」输入法</b><br/>
  基于 <a href="https://github.com/dengxuezhao/TypeFree"><code>dengxuezhao/TypeFree</code></a> 深度演进构建，纯原生 <b>Kotlin + Jetpack Compose + C++17 ARM64 NEON + librime 1.17.0 + sherpa-onnx + llama.cpp</b>。<br/>
  坚持 <b>本地优先 · 零订阅 · 零中心服务器 · 零隐私埋点</b>。
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Fork_of-dengxuezhao%2FTypeFree-6366F1?style=flat-square&logo=github" alt="Fork of TypeFree" />
  <img src="https://img.shields.io/badge/Layout-14键小鹤_%7C_26键_%7C_九键T9-10B981?style=flat-square" alt="Layouts" />
  <img src="https://img.shields.io/badge/Neural_Beam-C%2B%2B17_ARM64_NEON-EC4899?style=flat-square" alt="Neural Beam" />
  <img src="https://img.shields.io/badge/Engine-librime_1.17.0_%2B_Octagram-0EA5E9?style=flat-square" alt="librime 1.17.0" />
  <img src="https://img.shields.io/badge/Local_AI-sherpa--onnx_%2B_llama.cpp-F59E0B?style=flat-square" alt="Local AI" />
  <img src="https://img.shields.io/badge/Android-8.0%2B_(SDK_26~35)-brightgreen?style=flat-square" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/License-GPL_v3.0-blue.svg?style=flat-square" alt="License: GPL v3.0" />
</p>

---

## ✨ TypeNeo 核心特性一览

在继承上游 `TypeFree` 端侧离线语音 / BYOK AI 与原生 `librime` 底座的基础上，**TypeNeo** 聚焦「**14 键小鹤双拼极致整句体验**」「**端侧神经网络解码与热词生态**」「**高频效率工具打磨**」进行了系统性重构：

### 1. ⌨️ 14 键小鹤双拼 + 顶栏多音节组合拼音
- **14 键双拼人体工学布局**：采用 `QW ER TY UI OP / AS DF GH JK L / ZX CV BN M` 双字母合并布局，支持**点按双键模糊整句输入**、**左右滑精确输入单字母**、**上滑数字与快捷符号**，中英键盘高度统一零跳动。
- **顶栏多音节拼音组合选音**：上方独立悬浮拼音栏不再局限于逐字单音节筛选，输入如 `nihc` 时同步呈现 **`nihao` / `buhui` / `nihui`** 等高频多音节组合（遇零声母自动补隔音符如 `xi'an`）及单字音节；**一键锁定多音节**，并支持点击任意已锁拼音独立解锁或按退格逐段回退。
- **中英混输与邮箱补全**：内置 25k 英文前缀树词表与常用中英混输词库（如 `B站`、`WiFi`、`ChatGPT`、`DeepSeek`），14 键与九键 T9 均可无缝中英混打；输入 `@` 后自动联想常见邮箱域名。
- **全面覆盖主流拼音布局**：原生支持 **14 键小鹤双拼**、**26 键小鹤双拼**、**雾凇全拼（26 键）** 与 **九键拼音（T9）**。

### 2. 🧠 C++17 ARM64 NEON 端侧神经束搜索与双模型整句解码
- **自研端侧神经解码器（`neural_reranker.cpp`）**：针对 14 键与 26 键双拼长句构建 C++17 + ARM64 NEON（batch-4 GEMM）增量式神经束搜索（Beam Search）与整句重排器，采用**异步 latest-wins 调度**，打字跟手零阻塞。
- **双档离线神经模型按需切换**：内置支持轻量 **`6×256`（8.0 MB）** 与旗舰 **`8×448`（24.5 MB）** 两档端侧神经语言模型。
- **高精长句防误漏机制（`optB_v2`）**：
  - 基于 `base.dict.yaml` 的现代多音字先验，过滤/软惩罚罕见古音误漏；
  - 搜索阶段引入非累加双字词凝聚与自适应桥接救回，最终按精确 `logZ` 零回归融合，大幅提升 14 键长句 Top-1 / Top-3 命中率。
- **Octagram 语法模型与上下文重排**：支持 `librime-octagram` 语法模型（SHA-256 校验、HTTP Range 断点续传、分方案调优）与本地上下文/领域热度重排。

### 3. 📚 现代化开源词库生态 & 搜狗热词自动同步
- **精简聚焦拼音生态**：内置更新至 2026.12 的开源雾凇拼音（`rime-ice`）、纠错与口语护栏词表，移除非拼音形码冗余预置包，安装包与部署更轻快。
- **在线精选领域词包 + 每日热词自动同步**：应用内按需启用体育 / 科技 / 娱乐 / 游戏 / 成语 / 热梗 / THUOCL / zhwiki 等精选词包；支持基于 ETag 的每日热词与**搜狗热词 `.scel`（含 vE 布局解析）**轻量自动同步。
- **本地词库自由导入**：支持导入用户自定义词库（`.dict.yaml` / `.tsv` / `.txt` / `.scel`）带本地自动注音，以及仅保存在本地沙盒的通讯录联系人词库导入。

### 4. 📋 智能剪贴板 2.0：两列瀑布流紧凑卡片 + 大爆炸拆词
- **两列瀑布流紧凑排版**：采用 `LazyVerticalStaggeredGrid` 两列瀑布流与内容优先卡片设计，去除卡片顶部冗余空白栏及文字型按钮，正文顶格全宽展示、自适应行数；底部 18dp 微工具行收纳纯图标 `拆词 / 置顶 / 删除` 及内联子实体提取胶囊。
- **多实体智能一键提取**：自动识别剪贴板中的短信验证码、菜鸟/丰巢取件码（含 `3-2-1048` 货架码）、快递单号、网址、手机号、邮箱与收货地址。
- **三仓单向解耦 & 大爆炸拆词**：「全部 / 常用 / 提取」三仓独立管理（删「常用/提取」不反向删除「全部」原始记录，支持删后重复制再收录、取消置顶与手动录入）；点击任意卡片拆词图标即可进入本地「大爆炸拆词」自由点选词块组合粘贴。

### 5. 🎙️ 端侧离线 + BYOK AI 语音/写作 & 零 ANR 架构护栏
- **端侧离线与 BYOK 云端双轨 AI**：
  - 独立 `:local_ai` 进程集成 `sherpa-onnx` 离线语音（SenseVoiceSmall / Paraformer / Zipformer 等）与 `llama.cpp` 本地小模型净写改写，零 Key 断网可用；
  - 支持用户自带 Key（BYOK）直连 Google Gemini Live、火山豆包 SeedASR 2.0、阿里云百炼、DeepSeek、Groq 或本地 Ollama。
- **极简不打扰交互**：空格键长按即可随时语音听写并即时上屏；顶栏与联想条按需浮现 **🔍 问 AI（支持多轮追问）**、**✍️ 零读屏纯净帮写** 与 **✦ Jev 军师（脱敏读屏）**；内置 450+ 通用 Unicode 表情面板（6 大分类），默认关闭轻触按键浮窗。
- **极致性能与稳定性**：进程级非阻塞 `RimeBridge` 锁 + JNI `std::unique_lock(..., std::try_to_lock)` 彻底杜绝切换语言/词库重载 ANR；中英切换消除 Keystore/JNI 同步卡顿；14 键 Rime Poet 调优提速 4 倍。

---

## 🏗️ 架构与模块概览

```text
TypeFree (TypeNeo)
├── core/            # 纯 JVM 核心层（词库解析/ScelParser、热词/领域热度追踪、AI 协议与脱敏逻辑）
├── rime/            # C++17 NDK 层（librime 1.17.0 + lua/octagram/predict + ARM64 NEON 神经束搜索/重排器）
├── localai-native/  # 独立 :local_ai 进程 JNI 层（llama.cpp 端侧推理）
└── app/             # Android IME 服务、Jetpack Compose 键盘/剪贴板/设置 UI 与全量回归测试
```

更多历史与使用指南可参考 [`docs/`](docs/) 目录（如 [详细功能手册](docs/features-guide.md)、[国内 API 配置指南](docs/domestic-api-setup-guide.md)、[Jev 军师白皮书](docs/jev-decision-tree.md)）及架构规范 [AGENTS.md](AGENTS.md)。

---

## 💻 源码编译与测试

### 环境要求
- JDK 17（如 Eclipse Temurin 17）
- Android SDK（`compileSdk 35`）与 Android NDK / CMake

### 快速构建步骤

```bash
# 1. 克隆仓库
git clone https://github.com/fusangKBZ/TypeFree.git
cd TypeFree

# 2. 拉取并校验上游 librime 1.17.0 与 Boost C++ 依赖源码（首次本地编译需要）
bash rime/src/main/cpp/fetch_librime_deps.sh

# 3. 拉取并校验端侧离线 AI 依赖（sherpa-onnx AAR 与 llama.cpp 锁定提交，首次编译需要）
bash scripts/fetch_offline_deps.sh

# 4. 运行核心层与 Android 单元测试
./gradlew :core:test :app:testStandardDebugUnitTest

# 5. 编译 Debug / Release APK
./gradlew assembleStandardDebug
./gradlew assembleStandardRelease
# 输出路径: app/build/outputs/apk/standard/{debug,release}/
```

> **签名说明**：本地/CI 持久化签名通过环境变量 `TYPENEO_KEYSTORE_PATH`、`TYPENEO_KEYSTORE_PASSWORD`、`TYPENEO_KEY_ALIAS`、`TYPENEO_KEY_PASSWORD`（或本地忽略文件 `keystore.properties`）注入，仓库绝不跟踪任何密钥文件。

---

## 🔒 隐私与合规声明

1. **零中心服务器与零埋点**：不收集打字内容、无统计 SDK、无广告、无第三方追踪器。
2. **数据留存本地**：离线打字、神经束搜索、剪贴板记录、通讯录词库及离线 AI 推理均在设备本地沙盒完成；配置云端 API 时请求仅直连用户自填的服务商地址。
3. **敏感场景自动熔断**：密码框、支付及银行界面自动禁用读屏与学习；API Key 通过 Android Keystore / `EncryptedSharedPreferences` 加密保存。
4. **开源合规**：严格遵循 GPL-3.0 协议，仅包含开源词表与社区键位映射，不含任何受限私有商业码表。

---

## 🙏 致谢与开源许可

- 上游项目：[dengxuezhao/TypeFree](https://github.com/dengxuezhao/TypeFree)
- 核心开源依赖与词库：[rime/librime](https://github.com/rime/librime)、[iDvel/rime-ice](https://github.com/iDvel/rime-ice)、[k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)、[ggml-org/llama.cpp](https://github.com/ggml-org/llama.cpp)

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源，欢迎通过 [Issues](https://github.com/fusangKBZ/TypeFree/issues) 与 Pull Request 交流共建。
