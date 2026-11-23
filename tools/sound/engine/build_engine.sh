#!/usr/bin/env bash
# The built-in sound engine: libmousesound.so (soname libAkUnitySoundEngine.so, so the game's
# Wwise C# layer finds it under the name it imports), and msetool, the same engine as a
# command-line program for tests on the phone.
#
#   libogg, libvorbis   Xiph.org (BSD), built from source at the commits pinned below
#   aoTuV               (BSD) its codebooks, turned into mse_books.h by make_codebooks.py
#   vgmstream           (ISC) only its licence text (the Vorbis setup rebuild and the PTADPCM
#                       table are ported from it)
#   ww2ogg              (BSD) only its licence text (the setup rebuild comes from it, via vgmstream)
#
# usage: build_engine.sh <out dir> [<ak_pinvoke_map.txt>] [--tool]
#   -> <out dir>/libmousesound.so, the licence texts in .cache/sound-build/licenses/,
#      and with --tool work/sound/msetool
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
OUT=$1
MAP=${2:-"$ROOT/work/ak_pinvoke_map.txt"}
TOOL=0; for a in "$@"; do [ "$a" = --tool ] && TOOL=1; done
PY=${PY:-"$ROOT/.cache/venv/Scripts/python"}

SDK=$(cygpath -m "$LOCALAPPDATA/Android/Sdk")
NDK="$SDK/ndk/27.2.12479018"
NDK_BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
SRC="$ROOT/.cache/src"
B="$ROOT/.cache/sound-build"
mkdir -p "$OUT" "$B/licenses" "$B/obj" "$B/include/ogg"

fetch() {   # <dir> <repo> <commit>
    local d="$SRC/$1"
    if [ ! -d "$d/.git" ]; then git clone -q "$2" "$d"; fi
    if [ "$(git -C "$d" rev-parse HEAD)" != "$3" ]; then
        git -C "$d" cat-file -e "$3^{commit}" 2>/dev/null || git -C "$d" fetch -q origin "$3" || git -C "$d" fetch -q --unshallow origin
        git -C "$d" -c advice.detachedHead=false checkout -q "$3"
    fi
}
fetch ogg https://github.com/xiph/ogg.git 06a5e0262cdc28aa4ae6797627a783b5010440f0
fetch vorbis https://github.com/xiph/vorbis.git 1b75110b5a2754ba1931d82dd83cb822b266a21d
fetch vgmstream https://github.com/vgmstream/vgmstream.git 24ffd6ce3e1f34fdebf9f5316d18ad2e162838ce
fetch ww2ogg https://github.com/hcs64/ww2ogg.git 14ed9b0dd62e815a38702b5f03c57006cbe2501b
fetch opus https://github.com/xiph/opus.git ddbe48383984d56acd9e1ab6a090c54ca6b735a6     # v1.5.2
fetch aotuv https://github.com/AO-Yumi/vorbis_aotuv.git 01157fefa37709bb65bf06f7c7ee4b91c97ac8a4   # beta6.03-2018

cp "$SRC/opus/COPYING" "$B/licenses/libopus-COPYING.txt"
cp "$SRC/aotuv/LICENCE" "$B/licenses/aotuv-LICENCE.txt"
cp "$SRC/ogg/COPYING" "$B/licenses/libogg-COPYING.txt"
cp "$SRC/vorbis/COPYING" "$B/licenses/libvorbis-COPYING.txt"
cp "$SRC/vgmstream/COPYING" "$B/licenses/vgmstream-COPYING.txt"
cp "$SRC/ww2ogg/COPYING" "$B/licenses/ww2ogg-COPYING.txt"

# ogg's configured types header, for an LP64 target
{
    printf '#ifndef __CONFIG_TYPES_H__\n#define __CONFIG_TYPES_H__\n#include <stdint.h>\n'
    printf 'typedef int16_t ogg_int16_t;\ntypedef uint16_t ogg_uint16_t;\ntypedef int32_t ogg_int32_t;\n'
    printf 'typedef uint32_t ogg_uint32_t;\ntypedef int64_t ogg_int64_t;\ntypedef uint64_t ogg_uint64_t;\n#endif\n'
} > "$B/include/ogg/config_types.h"

# the codebook library, from aoTuV's own codebooks
"$PY" "$HERE/make_codebooks.py" generate "$(cygpath -w "$SRC/aotuv")" "$(cygpath -w "$B/include/mse_books.h")"
rm -f "$B/include/mse_codebooks.h"

# stubs for every entry point the engine does not implement
"$PY" "$HERE/gen_stubs.py" "$(cygpath -w "$MAP")" "$(cygpath -w "$HERE/stub_kinds.txt")" "$(cygpath -w "$B/stubs.S")"

CC="$NDK_BIN/clang.exe --target=aarch64-linux-android29"
CXX="$NDK_BIN/clang++.exe --target=aarch64-linux-android29"
INC="-I$(cygpath -m "$B/include") -I$(cygpath -m "$SRC/ogg/include") -I$(cygpath -m "$SRC/vorbis/include") -I$(cygpath -m "$SRC/vorbis/lib")"
CFLAGS="-O2 -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections"

# libogg + libvorbis (decoder side only), rebuilt when missing
VORBIS_SRC="mdct smallft block envelope window lsp lpc analysis synthesis psy info floor1 floor0 res0 mapping0 registry codebook sharedbook lookup bitrate"
objs=()
for f in bitwise framing; do
    o="$B/obj/ogg_$f.o"; [ -f "$o" ] || $CC $CFLAGS $INC -c "$(cygpath -m "$SRC/ogg/src/$f.c")" -o "$(cygpath -m "$o")"
    objs+=("$(cygpath -m "$o")")
done
for f in $VORBIS_SRC; do
    o="$B/obj/vorbis_$f.o"; [ -f "$o" ] || $CC $CFLAGS -w $INC -c "$(cygpath -m "$SRC/vorbis/lib/$f.c")" -o "$(cygpath -m "$o")"
    objs+=("$(cygpath -m "$o")")
done

# libopus (float build, plain C; the encoder files come along and are dropped by --gc-sections)
mk_list() {   # <file.mk> <variable>: the files a variable of opus's source lists names
    sed -n "/^$2 = /,/^\$/p" "$SRC/opus/$1" | tr -d '\134' | tr ' ' '\n' | grep '\.c$' || true
}
OPUS_INC="-I$(cygpath -m "$SRC/opus/include") -I$(cygpath -m "$SRC/opus/celt") -I$(cygpath -m "$SRC/opus/silk") -I$(cygpath -m "$SRC/opus/silk/float") -I$(cygpath -m "$SRC/opus/src")"
OPUS_DEF="-DOPUS_BUILD -DUSE_ALLOCA -DHAVE_LRINT -DHAVE_LRINTF -DFLOAT_APPROX"
for f in $(mk_list celt_sources.mk CELT_SOURCES) $(mk_list silk_sources.mk SILK_SOURCES) \
         $(mk_list silk_sources.mk SILK_SOURCES_FLOAT) $(mk_list opus_sources.mk OPUS_SOURCES) \
         $(mk_list opus_sources.mk OPUS_SOURCES_FLOAT); do
    o="$B/obj/opus_$(echo "$f" | tr '/' '_' | sed 's/\.c$//').o"
    [ -f "$o" ] || $CC $CFLAGS -w $OPUS_DEF $OPUS_INC -c "$(cygpath -m "$SRC/opus/$f")" -o "$(cygpath -m "$o")"
    objs+=("$(cygpath -m "$o")")
done
INC="$INC -I$(cygpath -m "$SRC/opus/include")"

ENGINE="bank decoder vorbis_ww opus_ww engine music fx mixer output api"
eobjs=()
for f in $ENGINE; do
    o="$B/obj/mse_$f.o"
    $CXX -std=c++17 $CFLAGS -fno-exceptions -fno-rtti -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers \
        -Wno-unused-const-variable -Wno-unused-variable $INC -c "$(cygpath -m "$HERE/$f.cpp")" -o "$(cygpath -m "$o")"
    eobjs+=("$(cygpath -m "$o")")
done
$CC -c "$(cygpath -m "$B/stubs.S")" -o "$(cygpath -m "$B/obj/stubs.o")"

$CXX -shared -static-libstdc++ -Wl,--gc-sections -Wl,-soname,libAkUnitySoundEngine.so -Wl,-z,max-page-size=16384 \
    -o "$(cygpath -m "$OUT/libmousesound.so")" "${eobjs[@]}" "$(cygpath -m "$B/obj/stubs.o")" "${objs[@]}" -laaudio -llog -lm
"$NDK_BIN/llvm-strip.exe" --strip-unneeded "$(cygpath -m "$OUT/libmousesound.so")"
ls -la "$OUT/libmousesound.so"

if [ $TOOL = 1 ]; then
    t="$B/obj/msetool.o"
    $CXX -std=c++17 -O2 -fPIE -fno-exceptions -fno-rtti -Wall -Wno-unused-parameter $INC -c "$(cygpath -m "$HERE/msetool.cpp")" -o "$(cygpath -m "$t")"
    mkdir -p "$ROOT/work/sound"
    $CXX -pie -static-libstdc++ -o "$(cygpath -m "$ROOT/work/sound/msetool")" "$(cygpath -m "$t")" "${eobjs[@]}" \
        "$(cygpath -m "$B/obj/stubs.o")" "${objs[@]}" -laaudio -llog -lm
    ls -la "$ROOT/work/sound/msetool"
fi
