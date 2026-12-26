#!/bin/sh
# 编译安卓版时要在 Mac 上跑 ICU 的打包小工具：把安卓版换成 Mac 版来执行
shift; exec "$(dirname "$0")/../src/runtime/build/icu/neutts_icupkg" "$@"
