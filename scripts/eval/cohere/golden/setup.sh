#!/bin/sh
# Builds the desktop harness for Cohere Small (#644) from the app's own speech sources. Run from anywhere.
# Run: build/install/golden/bin/golden <model_dir> <list.tsv> <out.jsonl>; a list row is kind<TAB>name<TAB>wav.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
app="$repo/app/src/main/java/com/envi/wispr"
mkdir -p "$here/src/asr" "$here/src/audio" "$here/src/text"
for f in SpeechRecognizer FloatSampleSource AsrCancellation AsrNativeResources AsrObserver CohereEngine CohereModel CohereRecipe CohereText; do
  ln -sf "$app/asr/$f.kt" "$here/src/asr/$f.kt"
done
ln -sf "$app/audio/PcmAudio.kt" "$here/src/audio/PcmAudio.kt"
ln -sf "$app/text/UnspacedWriting.kt" "$here/src/text/UnspacedWriting.kt"
ln -sf "$here/CohereGolden.kt" "$here/src/asr/CohereGolden.kt"
cp -R "$repo/gradle" "$here/" && cp "$repo/gradlew" "$here/"
cd "$here" && ./gradlew -q installDist
echo "built: $here/build/install/golden/bin/golden"
