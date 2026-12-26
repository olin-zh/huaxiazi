#!/bin/zsh
# 克隆声音（只在这台 Mac 上运行，不上传任何东西）
cd ${0:A:h} || exit 1
export PATH=/opt/homebrew/bin:$PATH
FF=(ffmpeg -nostdin -v error -y)
print "\n克隆声音：请只用自己的声音，或本人同意过的声音。\n"
read -r "f?1. 把录音文件拖进来，按回车：" || exit 1
f=${(Q)${f%%[[:space:]]#}}; f=${f/#\~/$HOME}
f=${f%"${f##*[![:space:]]}"}
[[ -f $f ]] || { print "找不到这个文件：$f"; exit 1; }
read -r "a?2. 从第几秒开始用（直接回车 = 从头）："; a=${a:-0}
read -r "n?3. 用几秒，建议 5 到 8（直接回车 = 8）："; n=${n:-8}
[[ $a == <->(|.<->) && $n == <->(|.<->) ]] || { print "秒数要填数字。"; exit 1; }
mkdir -p mine; $FF -ss $a -t $n -i "$f" -vn -ac 1 -ar 24000 mine/clip.wav || { print "这个文件读不出声音。"; exit 1; }
print "   先放一遍截出来的这段："; [[ -n $QUIET ]] || afplay mine/clip.wav
read -r "t?4. 照着刚才听到的，一字不差地写下来："; [[ -n $t ]] || { print "没有填文字。"; exit 1; }
read -r "l?5. 录音是中文还是日语（zh 或 ja，回车 = zh）："; l=${l:-zh}; [[ $l == (zh|ja) ]] || { print "请填 zh 或 ja。"; exit 1; }
read -r "k?6. 给声音起个名字（字母或数字）："; [[ $k == [A-Za-z0-9_-]## ]] 2>/dev/null || [[ $k =~ '^[A-Za-z0-9_-]+$' ]] || { print "名字请只用字母和数字。"; exit 1; }
./nt.sh --encoder models/neutts-voice-encoder-q8_0.gguf --clone mine/clip.wav --voice mine/$k.mtv --voice-text "$t" --voice-lang $l || exit 1
print -r -- "$l	$t" > mine/$k.txt
print "\n做好了。下面输入句子它就会念，直接回车退出。\n日语句子请在前面加 ja 和空格，例如：ja おやすみなさい\n"
i=0
while read -r "s?要念的话：" && [[ -n $s ]]; do
  g=zh; [[ $s == "ja "* ]] && { g=ja; s=${s#ja } }
  i=$((i+1)); o=mine/$k-$(date +%H%M%S)-$i.wav
  ./nt.sh --voice mine/$k.mtv --voice-text "$t" --voice-lang $l --lang $g --text "$s" --seed 5 --threads 4 --out $o >/dev/null 2> mine/err.log || { cat mine/err.log; continue }
  [[ -n $QUIET ]] || afplay $o; print "   已存到 $o"
done
print "再见。"
