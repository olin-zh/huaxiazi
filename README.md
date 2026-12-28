# 话匣子（huaxiazi）

[中文](#中文) · [日本語](#日本語) · [下载 / ダウンロード](https://github.com/olin-zh/huaxiazi/releases/latest) · [使い方ガイド](docs/使い方.md)

## 中文

安卓平板上的本地 AI 对话 App。模型在平板里运行，下载好以后不联网也能聊；对话只存在本机。

- 文字聊天、看图、语音输入、免按键语音通话（中文、日语）
- 可选联网查资料（默认关）；发网址就直接读网页，长文分段读，也看文章里的图
- 自带 7 个声音，也能用录音做自己的声音
- 对话模型、语音识别模型、语音包、引擎都在 App 里下载和更新
- 界面：简体中文、日语

### 需要什么

- Android 12 以上，64 位，骁龙 8 Elite 或 8 Elite Gen 5（用 NPU 运行模型）
- 默认模型约 25.5 GB，运行时约占 13 GB 内存；小模型约 7 GB
- 只在联想 Y700 无极（24 GB 内存）上实测过，其他机型不保证能用

### 安装和更新

1. 在[发布页](https://github.com/olin-zh/huaxiazi/releases/latest)下载 `huaxiazi-版本号.apk`，打开安装。
2. 设置 → 模型：下载一个对话模型。要看图就选标着“能看图”的。
3. 设置 → 语音：按需下载识别模型（473 MB）和语音包（144 MB）。

**更新时直接装新包，不要先卸载**：卸载会删掉对话、模型和自己做的声音。

## 日本語

Android タブレットの中で動く AI 会話アプリです。モデルを一度ダウンロードすれば、ネットにつながなくても使えます。会話は端末内だけに保存されます。

- 文字の会話、画像の読み取り、音声入力、ボタンを押さない音声通話（日本語・中国語）
- 必要なときだけネット検索（最初はオフ）。URL を送るとページの本文と画像を読みます
- 内蔵の声が 7 種類。録音から自分の声も作れます
- 会話モデル・音声認識・音声パック・エンジンは、すべてアプリ内でダウンロードと更新ができます

### 必要なもの

- Android 12 以降（64 ビット）、Snapdragon 8 Elite または 8 Elite Gen 5（NPU を使います）
- 標準モデルは約 25.5 GB、動作中のメモリは約 13 GB。小さいモデルは約 7 GB
- 動作を確認したのは Lenovo Y700 無極（メモリ 24 GB）だけです。ほかの機種での動作は保証しません

### インストールと更新

1. [リリースページ](https://github.com/olin-zh/huaxiazi/releases/latest)で `huaxiazi-（バージョン）.apk` をダウンロードして開きます。
2. 「設定」→「モデル」で会話モデルをダウンロードします。画像を使うなら「画像対応」のモデルを選んでください。
3. 必要に応じて「設定」→「音声」で認識モデル（473 MB）と音声パック（144 MB）をダウンロードします。

**更新するときは、アンインストールせずに新しい APK をそのまま入れてください。** アンインストールすると、会話・モデル・自分で作った声がすべて消えます。

くわしくは[使い方ガイド](docs/使い方.md)をご覧ください。

## 授权 / ライセンス

**整个 App 只限非商用。/ このアプリは非商用に限ります。**

- 自己写的代码：MIT，见 [LICENSE](LICENSE)
- 引擎 [MobiInfer](https://github.com/IPADS-SAI/Mobiinfer-Android)：Apache 2.0 加商用附加条款，商用要和作者另签协议（[全文](android/engine/src/upstream/assets/licenses/MobiInfer-LICENSE.txt)）。改过的文件开头有注明，改动列在 `mobiinfer/sync.py`
- 语音 [NeuTTS](https://github.com/neuphonic/neutts)：NeuTTS Open License 1.1（[全文](android/app/src/main/assets/licenses/neutts.txt)），用量上报已在编译时关掉
- 自带的 Mei、Wei、Hao、Haruka、Kenji 来自 Google 的 FLEURS 录音，CC BY 4.0（[说明](android/app/src/main/assets/licenses/neutts-voices.txt)）；“姐姐”由 Qwen3-TTS 的官方声音生成，不是模仿真人
- 语音识别：llama.cpp（MIT）；Cohere Transcribe 2.0 Nano（Apache 2.0）
- 对话模型由用户自己从 ModelScope 下载，按各模型的许可使用
- 其余组件见 `android/app/src/main/assets/licenses`

做新声音时，请只用自己的声音，或本人同意过的声音。/ 声を作るときは、自分の声か、本人が同意した声だけを使ってください。

## 开发

| 目录 | 内容 |
|---|---|
| `android/app` | 话匣子本身：网页界面（`assets`）和安卓外壳 |
| `android/engine` | MobiInfer 引擎。`src/upstream` 由 `mobiinfer/sync.py` 从上游源码和安装包生成，不要手改 |
| `neutts` | 语音：接口层 `app/`，语音包脚本 `build.sh`，Mac 上的声音小工具 `clone.sh` |
| `asr` | 语音识别库 `liblcasr.so`：接口层 `app/`、`build.sh`、llama.cpp 官方改动 `nano-support.patch` |
| `选定声音` | “姐姐”声音的参考音 |

编译 App：需要 JDK 21 和 Android SDK，在 `android/local.properties` 写上 `sdk.dir=SDK 路径`，然后：

```sh
cd android && ./gradlew assembleRelease
```

安装包用本机的调试签名，换一台电脑编译出来的包不能覆盖安装发布页的版本。

**语音包**（只有要改声音时才需要重做）：

1. `git clone https://github.com/neuphonic/neutts neutts/src`，切到 `4041ce5`，再 `git submodule update --init`
2. 从 Hugging Face 的 [neuphonic/neutts-mini-1](https://huggingface.co/neuphonic/neutts-mini-1)（要登录并同意条款）下载三个 `.gguf`、`LICENSE` 和 `japanese/` 到 `neutts/models`
3. 运行 `neutts/build.sh`，把 `neutts/out/` 里的 zip 传到发布页的 `voice-编号`；清单 `voice-pack.json` 会自动更新

**识别库**：把 llama.cpp `d317870` 放到 `asr/src`，打上 `nano-support.patch`（`src/llama-model.cpp` 要手动加一处：`case LLM_ARCH_COHERE_ASR_V2:` 放在 `return LLAMA_ROPE_TYPE_NEOX` 那一组），运行 `asr/build.sh`。

**引擎**：App 里能直接换 MobiInfer 的新旧版本。接口变了的版本要在电脑上更新：把上游源码放到 `mobiinfer/src`、同版安装包解开到 `mobiinfer/apk/x`，运行 `mobiinfer/sync.py`。
