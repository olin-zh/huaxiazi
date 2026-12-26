#!/bin/zsh
# 做语音包：NeuTTS 模型、日语词典、拼音数据和自带的声音，打成 zip 放到发布页，App 里下载。
# 用法：build.sh         做语音包 out/huaxiazi-voice-N.zip，并更新 App 里的清单 assets/voice-pack.json
#       build.sh android 重编安卓语音库 liblcvoice.so（仓库里已有编好的，改了 app/ 才需要）
# 需要：src/（NeuTTS 源码）和 models/（模型），取法见 ../README.md
set -e
cd ${0:A:h}
PACK=1   # 语音包的编号；内容变了就加 1，并在发布页新建 voice-N
export NEUTTS_TELEMETRY=0 DO_NOT_TRACK=1
if [[ ! -x src/runtime/build/neutts ]]; then
  cmake -S src/runtime -B src/runtime/build -G Ninja -DCMAKE_BUILD_TYPE=Release -DNEUTTS_TELEMETRY_URL= -DNEUTTS_TELEMETRY_DEFAULT=-1 > build-mac.log
  cmake --build src/runtime/build >> build-mac.log
fi
if [[ $1 == android ]]; then
  NDK=${ANDROID_NDK:?请设置 ANDROID_NDK}
  opt=()  # 源码第一次编译时会自动下载；本机已经有的就直接用
  for k in icu pyopenjtalk; do d=$PWD/src/runtime/build/_deps/neutts_$k-src; [[ -d $d ]] && opt+=(-DFETCHCONTENT_SOURCE_DIR_NEUTTS_${k:u}=$d); done
  cmake -S app -B build-android -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=31 -DCMAKE_CROSSCOMPILING_EMULATOR=$PWD/app/icupkg-on-host.sh \
    -DGGML_CPU_ARM_ARCH=armv8.2-a+fp16+dotprod $opt > build-android.log
  cmake --build build-android --target lcvoice lcvoice-test >> build-android.log
  cp build-android/liblcvoice.so ../android/app/src/main/jniLibs/arm64-v8a/
  exit
fi
D=$PWD/out/voice; rm -rf $D; mkdir -p $D/data $D/voices $D/licenses
cp models/neutts-{backbone,decoder,voice-encoder}-q8_0.gguf $D/
cp -R models/japanese $D/japanese
cp -R src/runtime/build/neutts-data/{base,english,zh_g2p.bin} $D/data/
cp models/LICENSE $D/licenses/NeuTTS-LICENSE.txt; cp src/runtime/THIRD_PARTY_NOTICES.md $D/licenses/; cp -R src/runtime/licenses $D/licenses/
cp ../android/app/src/main/assets/licenses/neutts-voices.txt $D/licenses/
# 自带的声音：姐姐（用 选定声音/平板用-*.wav 做的）和 NeuTTS 官方的几个
typeset -A say=(zh '真的吗？你好厉害呀！' ja 'えっ、ほんとに？すごいじゃない！') wav=(zh 中文 ja 日语)
for l in zh ja; do ./nt.sh --encoder models/neutts-voice-encoder-q8_0.gguf --clone ../选定声音/平板用-$wav[$l]短样音.wav --voice $D/voices/jiejie-$l.mtv --voice-text $say[$l] --voice-lang $l; done
python3 - src/neutts/voices $D $PACK ../android/app/src/main/assets/voice-pack.json <<'PY'
import hashlib, json, pathlib, shutil, sys, zipfile
src, d, n, to = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3], sys.argv[4]
stock = json.load(open(src / "voices.json"))
voices = [dict(id="jiejie-zh", lang="zh", name="姐姐", text="真的吗？你好厉害呀！"), dict(id="jiejie-ja", lang="ja", name="姐姐", text="えっ、ほんとに？すごいじゃない！")]
for k, name in (("mei", "Mei（女）"), ("wei", "Wei（男）"), ("hao", "Hao（男）"), ("haruka", "Haruka（女）"), ("kenji", "Kenji（男）")):
    shutil.copy(src / f"{k}.mtv", d / "voices"); voices.append(dict(id=k, lang=stock[k]["language"], name=name, text=stock[k]["transcript"]))
z = d.parent / f"huaxiazi-voice-{n}.zip"
names = sorted(str(p.relative_to(d)) for p in d.rglob("*") if p.is_file() and p.name != ".DS_Store")
with zipfile.ZipFile(z, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as o:
    for x in names:   # 时间写死：内容一样，打出来的包就一样
        i = zipfile.ZipInfo(x, (2026, 1, 1, 0, 0, 0)); i.compress_type = zipfile.ZIP_DEFLATED; i.external_attr = 0o644 << 16
        o.writestr(i, (d / x).read_bytes())
json.dump(dict(url=f"https://github.com/olin-zh/huaxiazi/releases/download/voice-{n}/{z.name}", bytes=z.stat().st_size, sha256=hashlib.sha256(z.read_bytes()).hexdigest(),
    files={x: (d / x).stat().st_size for x in names if not x.startswith("licenses/")}, voices=voices), open(to, "w"), ensure_ascii=False, indent=1)
print(z, round(z.stat().st_size / 1e6), "MB")
PY
