# 小鹤双拼 14 键离线解码评测

## 输入和排序

Rime 原先会把多种拼音合并到同一组按键。部分句子只保留一两条整句，后面紧跟单字。只在已有列表中换顺序，无法补回缺失的整句。

新增的 Flypy14Decoder 在完整的 2 至 20 个音节上同时尝试单字和 2 至 7 字的词组。每个位置保留最多 16 条不同路径，按字的常用读音、前两个字的条件概率、相邻词和整词频率计分。退格和改字会检查每一段的原始按键、字表、读音概率和相邻词，再复用相同的前缀。精确滑键需要匹配原始双拼码。拼音锁定、选择了部分汉字、全小写滑键、固定排序和无痕输入沿用原流程。未加载或加载失败时也沿用原流程。

直接命中的词条通常优先。短词有明确前文时可以换首选，二字词需要原生完整候选才能替换第一名。合并时去重，通常保留原首选在前两位，随后仍执行个人选词、单字位置和中英文混排规则。手动选中的短词继续使用原有学习开关。新增解码器只在当前组合期间缓存路径，不写入前文。用户另行安装的完整神经模型可以在异步更新时改变排名。

## 复测方法

使用 Android 14 的一次性 x86_64 模拟器，运行标准 Debug 包的实际 Rime 引擎。不开启个人选词记录，不安装可选神经模型。输入来自 [sentences-ctx-v1](https://github.com/metasequoiaime/chinese-ime-lm/tree/main/eval/sentences-ctx-v1)，只选可以用内置单字读音切分的完整拼音，统一转换为合并键轻触。每组按样本 ID 的 SHA-256 排序，前 160 条用于开发，再取 160 条独立验证。每批包含对话词、正式文本词、对话短句和正式文本短句各 160 条。答案只用于校对音节边界及本机评分，模拟器收到样本 ID、按键和最多 32 字的前文。两份导出脚本都不读取测试样本。

先预热 20 条，逐键调用 onKey，最后一个键返回后立即冻结候选。前五命中要求目标完整出现在前五个位置。时间只包含引擎按键处理，不含触摸、绘制、首次部署、加载和异步更新。每条独立输入，无自学习。结果衡量这一批公开输入，不代表某位用户的实际命中率。

| 独立样本 | 条数 | 旧版首选 | 新版首选 | 旧版前五 | 新版前五 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 对话词 | 160 | 92 | 106 | 115 | 139 |
| 正式文本词 | 160 | 96 | 105 | 121 | 139 |
| 对话短句 | 160 | 40 | 74 | 53 | 104 |
| 正式文本短句 | 160 | 37 | 58 | 55 | 84 |
| 合计 | 640 | 265 | 343 | 344 | 466 |

独立样本有 88 条新增首选命中，10 条从第一位退到第二位。原来前五命中的样本全部保留。仍有 174 条目标未进入前五，例如“房费多少”。开发批次的首选从 279 条增加到 337 条，前五从 358 条增加到 456 条。

先关闭并行构建，再在同一模拟器上依次执行两版。7428 次按键的中位耗时从 1.295 ms 增至 1.353 ms，P95 从 2.102 ms 增至 2.790 ms，P99 从 2.744 ms 增至 3.948 ms。两轮独立样本的前十候选顺序均一致。正式包另做了实际键盘点按验证，在系统设置搜索框输入“这家酒店的地址在哪里呢”，退格并重新输入最后一键，点选首项后检查了文本框内容。

## 重建资源

- [雾凇拼音基础词库](https://github.com/iDvel/rime-ice/blob/2026.06.30/cn_dicts/base.dict.yaml) 按 GPL-3.0-only 使用。取权重至少 500 的常用词组，校验小鹤编码，缩减为 265496 条带精确读音的记录。每个按键序列最多保留 16 条。项目根目录包含 GPL 文本。
- [chinese-ime-lm 的 6×256 模型](https://github.com/metasequoiaime/chinese-ime-lm/releases/tag/rerank-v2-safetensors) 仅在导出时运行，APK 包含稀疏的量化预测表、来源说明和 Apache-2.0 许可文本。导出依赖 Python、NumPy 和 PyTorch。两项输入均校验 SHA-256。

```powershell
python scripts/build_flypy14_words.py .\base.dict.yaml
python scripts/build_flypy14_lm.py .\rerank-6x256.safetensors
```

## 运行基准

准备一台独立的测试模拟器，将 adb 加入 PATH。安装应用和测试包，打开应用，选用小鹤双拼 14 键，等待部署完成。把上述公开样本的 pool.jsonl 存入测试目录，脚本会校验 Git blob ID。每批输出保存在该目录。示例使用模拟器编号 emulator-5584。

```powershell
.\gradlew.bat :app:assembleStandardDebug :app:assembleStandardDebugAndroidTest
adb -s emulator-5584 install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
adb -s emulator-5584 install -r app/build/outputs/apk/androidTest/standard/debug/app-standard-debug-androidTest.apk
python scripts/bench_flypy14.py .\cases --serial emulator-5584
python scripts/bench_flypy14.py .\cases --serial emulator-5584 --offset 160
python scripts/bench_flypy14.py .\cases .\cases\result-160.tsv --offset 160
```
