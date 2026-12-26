#!/bin/bash
# Lance un vrai OBS sans écran avec la source PACAM et enregistre une capture.
# usage : essai_obs.sh <pacam.so> <capture.png> <réglages JSON de la source> [secondes]
set -e
SO=$1; OUT=$2; SET=$3; SECS=${4:-9}
R=$(cd "$(dirname "$0")/.." && pwd)
export HOME=${OBS_TEST_HOME:-$(mktemp -d)}; C=$HOME/.config/obs-studio
mkdir -p $C/plugins/pacam/bin/64bit $C/basic/scenes $C/basic/profiles/T
cp "$SO" $C/plugins/pacam/bin/64bit/pacam.so; rm -rf $C/plugins/pacam/data; cp -r $R/plugin/data $C/plugins/pacam/data
printf '[General]\nFirstRun=true\nLastVersion=503316482\nEnableAutoUpdates=false\nInfoIncrement=99\n[Basic]\nProfile=T\nProfileDir=T\nSceneCollection=T\nSceneCollectionFile=T\n' > $C/global.ini
printf '[General]\nName=T\n[Video]\nBaseCX=1280\nBaseCY=720\nOutputCX=1280\nOutputCY=720\n' > $C/basic/profiles/T/basic.ini
cat > $C/basic/scenes/T.json <<J
{"name":"T","current_scene":"S","current_program_scene":"S","scene_order":[{"name":"S"}],"sources":[
{"id":"scene","name":"S","settings":{"id_counter":1,"items":[{"name":"P","id":1,"visible":true,"bounds":{"x":1280,"y":720},"bounds_type":2,"bounds_align":0,"align":5,"pos":{"x":0,"y":0},"scale":{"x":1,"y":1}}]}},
{"id":"pacam_source","name":"P","settings":$SET}]}
J
export LIBGL_ALWAYS_SOFTWARE=1 QT_QPA_PLATFORM=xcb LANG=C.UTF-8
xvfb-run -a -s "-screen 0 1400x1000x24" bash -c "
 obs --multi --disable-shutdown-check --disable-updater --minimize-to-tray=false > $HOME/obs.log 2>&1 & P=\$!
 sleep $SECS; import -window root '$OUT'; kill \$P; for i in 1 2 3 4 5 6 7 8; do kill -0 \$P 2>/dev/null || exit 0; sleep 1; done; echo 'OBS ne se ferme pas'; kill -9 \$P" || true
grep -E "PACAM|pacam|Segm|leak" $HOME/obs.log || tail -20 $HOME/obs.log
