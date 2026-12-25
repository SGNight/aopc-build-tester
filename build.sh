#!/bin/bash
# SPDX-License-Identifier: MIT
# build.sh -- build the AOPC Build Tester APK, for arm64-v8a or armeabi-v7a.
#
# The probe is a REAL ARM app: an APK with an ARM native library, so that
# installd picks the ARM ABI as its primary ABI and the zygote forks it with
# the ARM guest ISA.  That is the process a game runs in, and it is the only
# process in which ART asks the native bridge for os.arch.
#
#   ./build.sh [output-dir]                  # default: /tmp/aopc-osarch-probe
#   ./build.sh --abi armeabi-v7a             # the 32-bit ARM build
#   ./build.sh --abi arm64-v8a --out DIR     # the 64-bit one, into DIR
#   TARGET_SDK=37 ./build.sh                 # build for a newer target SDK
#
# The two ABIs are the same app: the Java half is the same code, and the
# native half is the same code with the syscall layer built for the ISA it
# is running on (the numbers and the registers differ -- arm64's syscall
# number is in x8, arm32's is in r7, and the EABI numbers are the legacy
# ones plus 0x400000).  The port itself runs arm64 guests only, so the
# 32-bit build is for a real 32-bit ARM device.
#
# The target SDK matters to the MEASUREMENT: Android 17 refuses reflective
# writes to static final fields in apps that target API 37+ (the field is a
# "trusted final"), and the port's own SDK is 37 -- so the same probe is
# built twice, once for 36 and once for 37, and the two runs answer the
# question "can an app on this port write Build.CPU_ABI at all".
#
# Everything comes out of the tree: the JDK (prebuilts/jdk/jdk21), the SDK
# tools (prebuilts/sdk/tools/linux: aapt2, d8, apksigner, zipalign) and the
# public android.jar.  The arm64 library is built with the HOST clang
# (--target=aarch64-linux-android, -nostdlib): it has no dependencies, so it
# needs no bionic sysroot, and it loads under the translator as it is.
#
# The signed APK is printed at the end, with its digest: a probe that was
# built and not compared is a probe nobody knows which build it was.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# The tree this probe is built against.  The walk up finds it when the probe
# sits inside the port's tree; AOSP_ROOT overrides it when it does not (the
# copy in the LDPlayer analysis folder is outside the tree).
root=${AOSP_ROOT:-}
if [ -z "$root" ]; then
    d="$here"
    while [ "$d" != "/" ]; do
        if [ -d "$d/android_17" ]; then root="$d"; break; fi
        d="$(dirname "$d")"
    done
fi
[ -n "$root" ] || root=/run/media/lenovo/Dev/android17/AOPC-A17
tree="$root/android_17"
# The tree is not optional: the JDK, the SDK tools, android.jar and the JNI
# headers all come out of it.  A copy of this app outside the port's own tree
# has to say where its tree is.
[ -d "$tree" ] || { echo "!! no AOSP tree at $tree -- set AOSP_ROOT to a checkout that has prebuilts/ and libnativehelper/" >&2; exit 1; }

# The ABI, and the two things that follow from it: the clang target and the
# directory the library is packaged into.
ABI=arm64-v8a
out=""
while [ $# -gt 0 ]; do
    case "$1" in
        --abi) ABI=${2:?--abi needs a value}; shift 2 ;;
        --abi=*) ABI=${1#--abi=}; shift ;;
        --out) out=${2:?--out needs a value}; shift 2 ;;
        -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
        *) out=$1; shift ;;
    esac
done
out=${out:-/tmp/aopc-osarch-probe}
case "$ABI" in
    arm64-v8a|arm64|aarch64)
        ABI=arm64-v8a
        TRIPLE=aarch64-linux-android
        LIBDIR=lib/arm64-v8a
        ;;
    armeabi-v7a|armv7a|arm32)
        ABI=armeabi-v7a
        TRIPLE=armv7a-linux-androideabi
        LIBDIR=lib/armeabi-v7a
        ;;
    *)
        echo "!! unknown ABI: $ABI (arm64-v8a or armeabi-v7a)" >&2
        exit 1
        ;;
esac
TARGET_SDK=${TARGET_SDK:-36}

JAVAC="$tree/prebuilts/jdk/jdk21/linux-x86/bin/javac"
KEYTOOL="$tree/prebuilts/jdk/jdk21/linux-x86/bin/keytool"
SDKT="$tree/prebuilts/sdk/tools/linux"
D8_JAR="$SDKT/lib/d8.jar"
APKSIGNER_JAR="$SDKT/lib/apksigner.jar"
AAPT2="$SDKT/bin/aapt2"
ZIPALIGN="$SDKT/bin/zipalign"
ANDROID_JAR="$tree/prebuilts/sdk/36.1/public/android.jar"

# The d8 and apksigner WRAPPERS look for their jar next to themselves and one
# level up, and the tree keeps it in lib/ next to bin/ -- so they are run as
# the java tools they are, with the jar named.
JAVA=${JAVA:-java}

for t in "$JAVAC" "$KEYTOOL" "$D8_JAR" "$APKSIGNER_JAR" "$AAPT2" "$ZIPALIGN" "$ANDROID_JAR"; do
    [ -e "$t" ] || { echo "!! $t is missing" >&2; exit 1; }
done
command -v clang >/dev/null || { echo "!! no clang on PATH for the arm64 library" >&2; exit 1; }

rm -rf "$out"
mkdir -p "$out/classes" "$out/dex" "$out/pkg/$LIBDIR"

# The app carries its own copy of the port's path list, because it cannot
# read the port's (the file is root's and /proc/aopc/policy is 0600).  A
# copy that is not the list is a hole: a path the port hides and the tester
# does not ask about is a path the report never mentions, and a path the
# tester asks and the port does not hide is a path the report calls a leak
# for ever.  So the two are compared here, and a stale copy fails the build.
POLICY_FILE="$root/android_17/device/aopc/aopc/identity/policy.paths"
if [ -f "$POLICY_FILE" ]; then
    echo "== the path list: the app's copy against the port's own"
    python3.11 "$here/check-policy-copy.py" "$POLICY_FILE" \
        "$here/src/aopc/osarch/probe/ProbeActivity.java" \
        || { echo "!! the app's copy of the path list is stale" >&2; exit 1; }
else
    echo "   warn: no $POLICY_FILE, so the copy is not checked"
fi

# The app carries a copy of the port's PROPERTY TABLE too, for the same
# reason: the table is root's and its directory is 0700, so the app cannot
# read it and carries the parts it measures.  A copy that is not the table
# is the same hole: a name the table hides and the tester does not ask
# about is a name the report never mentions, and a name the tester asks
# that the table does not carry is a name measured against a value nobody
# holds.  So the two are compared here as well.
IDENTITY_FILE="$root/android_17/device/aopc/aopc/identity/identity.env"
# The framework's own name for the blindfold property.  If the framework
# renames it, the table's pattern goes stale with it, and only the check
# below says so.
FRAMEWORK_FILE="$root/android_17/frameworks/base/core/java/android/hardware/input/InputManagerGlobal.java"
if [ -f "$IDENTITY_FILE" ]; then
    echo "== the property table: the app's copy against the port's own"
    identity_args=("$IDENTITY_FILE" "$here/src/aopc/osarch/probe/ProbeActivity.java" "$FRAMEWORK_FILE")
    if [ ! -f "$FRAMEWORK_FILE" ]; then
        echo "   warn: no $FRAMEWORK_FILE, so the framework's own name is not checked"
    fi
    # The anti-cheat's own property conditions: the records whose checks
    # decide whether a brand fires, and so whether the verdict is a brand's
    # name or UnknownX86.  The tester has to ask every one of them, or the
    # table's hiding of them is an intention and not a measurement.
    RULES_FILE="$root/docs/codm/data/ace-emulator-rules.tsv"
    if [ -f "$RULES_FILE" ]; then
        identity_args+=("$RULES_FILE")
    else
        echo "   warn: no $RULES_FILE, so the anti-cheat's own property conditions are not checked"
    fi
    python3.11 "$here/check-identity-copy.py" "${identity_args[@]}" \
        || { echo "!! the app's copy of the property table is stale" >&2; exit 1; }
else
    echo "   warn: no $IDENTITY_FILE, so the copy is not checked"
fi

echo "== compiling the probe"
# The java file sits in its package's directory, the way the tree's own lint
# wants it (tools/precheck-lint.py: the package must match the directory).
"$JAVAC" -nowarn --release 17 -classpath "$ANDROID_JAR" -d "$out/classes" \
    $(find "$here/src" -name '*.java' | sort)

echo "== dexing"
# javac writes the PACKAGE directory tree, so the class file is not where the
# source file is.
"$JAVA" -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 28 --lib "$ANDROID_JAR" \
    --output "$out/dex" $(find "$out/classes" -name '*.class' | sort)
cp "$out/dex/classes.dex" "$out/pkg/classes.dex"

echo "== the $ABI marker library"
# -ffreestanding: the jni.h wants <stdarg.h> and <stdint.h>, and without it
# clang looks for the HOST's glibc headers, which are x86_64's.
#
# The GPU half needs dlopen and dlsym, and the library has no dependency at
# all (-nostdlib), so the two are asked for weakly and resolved at load
# time.  For that there has to be a libdl in the process, and the guest's
# linker only loads one when something asks for it: a stub that carries
# nothing but the SONAME gives the probe a DT_NEEDED for it, and the two
# symbols are then bound from the real one.
printf '' > "$out/empty.c"
clang --target="$TRIPLE" -ffreestanding -fPIC -shared -nostdlib -fuse-ld=lld \
    -Wl,-soname,libdl.so -o "$out/libdl.so" "$out/empty.c"
# The same for libc: the property read needs __system_property_get, and a
# symbol that is not in the library's own scope is not bound at load time.
clang --target="$TRIPLE" -ffreestanding -fPIC -shared -nostdlib -fuse-ld=lld \
    -Wl,-soname,libc.so -o "$out/libc.so" "$out/empty.c"
clang --target="$TRIPLE" -ffreestanding -fPIC -shared -nostdlib -fuse-ld=lld \
    -I "$tree/libnativehelper/include_jni" \
    -I "$tree/external/vulkan-headers/include" \
    -Wl,--no-as-needed -L "$out" -l:libdl.so -l:libc.so \
    -Wl,-z,noexecstack -o "$out/pkg/$LIBDIR/libaopcprobe.so" "$here/probe.c"
readelf -dW "$out/pkg/$LIBDIR/libaopcprobe.so" | grep -E 'NEEDED|SONAME'
readelf -h "$out/pkg/$LIBDIR/libaopcprobe.so" | grep -E "Machine|Type"
readelf -sW "$out/pkg/$LIBDIR/libaopcprobe.so" | grep -c "Java_aopc_osarch_probe"

echo "== linking the manifest (target SDK $TARGET_SDK)"
# The manifest carries the target SDK, so it is rewritten here rather than
# overridden on the command line -- the runtime reads the manifest.
sed "s/targetSdkVersion=\"[0-9]*\"/targetSdkVersion=\"$TARGET_SDK\"/" \
    "$here/AndroidManifest.xml" > "$out/AndroidManifest.xml"
"$AAPT2" link -o "$out/base.apk" -I "$ANDROID_JAR" \
    --manifest "$out/AndroidManifest.xml" \
    --min-sdk-version 28 --target-sdk-version "$TARGET_SDK" \
    --version-code 1 --version-name 1.0

echo "== packaging"
cp "$out/base.apk" "$out/probe.apk"
( cd "$out/pkg" && zip -q "$out/probe.apk" classes.dex "$LIBDIR/libaopcprobe.so" )
"$ZIPALIGN" -f 4 "$out/probe.apk" "$out/probe-aligned.apk"

echo "== signing"
# The keystore lives OUTSIDE the output directory: the output is wiped at the
# start of every build, and a fresh keystore means a fresh signature -- which
# the device refuses as an update of an installed package.
#
# It lives NEXT TO THE SCRIPT, and that is the point: in /tmp it did not
# survive a reboot, and a reboot regenerated it, and the rebuilt probe could no
# longer be installed over the installed one (INSTALL_FAILED_UPDATE_INCOMPATIBLE
# -- the signatures differ).  The key is git-ignored: it is a test key with a
# known password, not a secret, and it must not be regenerated silently.
KEYSTORE=${PROBE_KEYSTORE:-$here/keystore.jks}
[ -f "$KEYSTORE" ] || "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" \
    -storepass android -keypass android -alias probe -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=osarch probe" >/dev/null 2>&1
"$JAVA" -cp "$APKSIGNER_JAR" com.android.apksigner.ApkSignerTool sign \
    --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --out "$out/probe-signed.apk" "$out/probe-aligned.apk"
"$JAVA" -cp "$APKSIGNER_JAR" com.android.apksigner.ApkSignerTool verify --print-certs \
    "$out/probe-signed.apk" | head -3
echo "== the probe"
ls -l "$out/probe-signed.apk"
sha256sum "$out/probe-signed.apk"
