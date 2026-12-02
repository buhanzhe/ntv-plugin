#!/usr/bin/env bash
# Build native Python extensions with the API 14 toolchain.
set -euo pipefail

output=$1
cache=$2
toolchain=$3
python_src=$4
python_build=$5
jobs=${JOBS:-4}
mkdir -p "$cache"
cd "$cache"

fetch() {
    local file=$1 url=$2 sha=$3
    if [[ ! -f $file ]]; then
        curl --fail --location --silent --show-error --retry 2 --max-time 180 "$url" -o "$file.part"
        echo "$sha  $file.part" | sha256sum --check --status
        mv "$file.part" "$file"
    fi
    echo "$sha  $file" | sha256sum --check --status
}

fetch lxml-6.2.0.tar.gz https://files.pythonhosted.org/packages/2e/42/3757a054edc6945e7934a1d8fff607eb8c105883f4ccdae5fc68e5dfab87/lxml-6.2.0.tar.gz \
    07f185a5757e24bef8ebfe1eeeae4ea903f0a168b647f2b9bd1c88193ca0c412
fetch libxml2-2.15.4.tar.xz https://download.gnome.org/sources/libxml2/2.15/libxml2-2.15.4.tar.xz \
    98087fd181d9070724f3fbc65c7377db03038eb92bd882374daff44940138821
fetch libxslt-1.1.45.tar.xz https://download.gnome.org/sources/libxslt/1.1/libxslt-1.1.45.tar.xz \
    9acfe68419c4d06a45c550321b3212762d92f41465062ca4ea19e632ee5d216e
fetch xz-5.8.4.tar.xz https://deb.debian.org/debian/pool/main/x/xz-utils/xz-utils_5.8.4.orig.tar.xz \
    4ce24038fd4221e0d13bc1a2de7a4db56e90b92b3bf75321f6c14be73f65de4b
[[ -d lxml-6.2.0 ]] || tar -xf lxml-6.2.0.tar.gz
[[ -d libxml2-2.15.4 ]] || tar -xf libxml2-2.15.4.tar.xz
[[ -d libxslt-1.1.45 ]] || tar -xf libxslt-1.1.45.tar.xz
[[ -d xz-5.8.4 ]] || tar -xf xz-5.8.4.tar.xz

cc="$toolchain/bin/arm-linux-androideabi-clang"
export CC="$cc" AR="$toolchain/bin/arm-linux-androideabi-ar" RANLIB="$toolchain/bin/arm-linux-androideabi-ranlib"
flags=(-march=armv7-a -mfpu=vfpv3-d16 -mfloat-abi=softfp -fPIC -Os)
export CFLAGS="${flags[*]}" LDFLAGS="-Wl,--hash-style=sysv"
prefix="$cache/xml"
export PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig" PKG_CONFIG_PATH=""
if [[ ! -f "$prefix/lib/libxml2.a" ]]; then
    mkdir -p build-libxml2
    (cd build-libxml2
     "$cache/libxml2-2.15.4/configure" --host=arm-linux-androideabi --prefix="$prefix" \
        --enable-static --disable-shared --without-python --without-iconv --without-icu \
        --without-lzma --without-zlib >configure.log 2>&1 || { tail -40 configure.log; exit 1; }
     make -j"$jobs" install >build.log 2>&1 || { tail -40 build.log; exit 1; })
fi
if [[ ! -f "$prefix/lib/libxslt.a" ]]; then
    mkdir -p build-libxslt
    (cd build-libxslt
     "$cache/libxslt-1.1.45/configure" --host=arm-linux-androideabi --prefix="$prefix" \
        --with-libxml-prefix="$prefix" --enable-static --disable-shared --without-python --without-crypto \
        >configure.log 2>&1 || { tail -40 configure.log; exit 1; }
     make -j"$jobs" install >build.log 2>&1 || { tail -40 build.log; exit 1; })
fi

dest="$output/lib/python3.11"
package="$cache/lxml-6.2.0/src/lxml"
mkdir -p "$dest/lxml"
(cd "$package"
 find . -type f \( -name '*.py' -o -name '*.xsl' \) -print0 |
    while IFS= read -r -d '' path; do install -Dm644 "$path" "$dest/lxml/$path"; done)
for module in etree objectify; do
    "$cc" "${flags[@]}" -shared -Wl,--no-undefined,--hash-style=sysv \
        -I"$python_src/Include" -I"$python_build" -I"$package/includes" -I"$prefix/include" -I"$prefix/include/libxml2" \
        "$package/$module.c" -L"$output/lib" -lpython3.11 \
        "$prefix/lib/libexslt.a" "$prefix/lib/libxslt.a" "$prefix/lib/libxml2.a" -ldl -lm \
        -o "$dest/lxml/$module.so"
    "$toolchain/bin/arm-linux-androideabi-strip" --strip-unneeded "$dest/lxml/$module.so"
done
cp "$cache/lxml-6.2.0/doc/licenses/BSD.txt" "$dest/lxml/LICENSE.txt"
cp "$cache/libxml2-2.15.4/Copyright" "$dest/lxml/LIBXML2-LICENSE.txt"
cp "$cache/libxslt-1.1.45/Copyright" "$dest/lxml/LIBXSLT-LICENSE.txt"

xz="$cache/lzma"
if [[ ! -f "$xz/lib/liblzma.a" ]]; then
    mkdir -p build-xz
    (cd build-xz
     "$cache/xz-5.8.4/configure" --host=arm-linux-androideabi --prefix="$xz" \
        --enable-static --disable-shared --disable-xz --disable-xzdec --disable-lzmadec \
        --disable-lzmainfo --disable-doc --disable-nls --disable-threads \
        >configure.log 2>&1 || { tail -40 configure.log; exit 1; }
     make -j"$jobs" install >build.log 2>&1 || { tail -40 build.log; exit 1; })
fi
mkdir -p "$dest/lib-dynload"
"$cc" "${flags[@]}" -shared -Wl,--no-undefined,--hash-style=sysv \
    -DPy_BUILD_CORE_MODULE=1 -I"$python_src/Include" -I"$python_src/Include/internal" \
    -I"$python_build" -I"$xz/include" \
    "$python_src/Modules/_lzmamodule.c" -L"$output/lib" -lpython3.11 "$xz/lib/liblzma.a" \
    -o "$dest/lib-dynload/_lzma.so"
"$toolchain/bin/arm-linux-androideabi-strip" --strip-unneeded "$dest/lib-dynload/_lzma.so"
cp "$cache/xz-5.8.4/COPYING.0BSD" "$dest/LIBLZMA-LICENSE.txt"
echo "Built lxml and lzma for Android API 14"
