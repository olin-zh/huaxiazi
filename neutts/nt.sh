#!/bin/zsh
# NeuTTS 命令行（关掉上报），build.sh 和 clone.sh 用
cd ${0:A:h}; export NEUTTS_TELEMETRY=0 DO_NOT_TRACK=1
exec src/runtime/build/neutts --backbone models/neutts-backbone-q8_0.gguf --decoder models/neutts-decoder-q8_0.gguf --data src/runtime/build/neutts-data --neural-engine off "$@"
