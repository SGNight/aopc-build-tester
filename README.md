# AOPC Build Tester

An **ARM APK** that reports what an app really sees on an Android device — the
identity (`android.os.Build`), the GPU's own answers (Vulkan, EGL, OpenGL), the
DRM plugin, the native bridge that runs the app, and the anti-cheat's own x86
scans — measured **in the process a game actually runs in**.

It is the instrument of the **AOPC-A17 port** (an Android 17 x86_64 port
with an ARM native bridge), but the app is standalone: **MIT licensed**, no
AOSP-derived code, and it builds and runs against any AOSP tree.

Package name: `aopc.osarch.probe` · Label: **AOPC Build Tester** ·
Min SDK 28 · Target SDK 36 (37 with `TARGET_SDK=37`).

## Why an ARM app

`os.arch` is the JVM property `System.getProperty("os.arch")`. ART overrides it
**only when the native bridge is initialised**, and the bridge is initialised
**only for an app whose ISA is not the runtime's**
(`art/runtime/runtime.cc:1282`, reached from
`art/runtime/native/dalvik_system_ZygoteHooks.cc:428`).

So an **x86_64** app — launcher3, systemui — never asks the bridge and keeps
`uname()`'s answer. That is the correct answer for it, and measuring there says
nothing about a game.

A game is an **ARM** app: it is installed as `arm64-v8a` (or `armeabi-v7a`) and
the zygote forks it with the ARM guest ISA. To measure one, the APK needs an
ARM native library — an APK without one is an x86_64 app on such a port.
`probe.c` is that library: a marker, with no dependencies at all.

## What it prints

One fact per line, the label is what a script greps for, the value is the
answer:

```
before: CPU_ABI=…  CPU_ABI2=…  SUPPORTED_ABIS=[…]  os.arch=…  uname.machine=…
jni before: CPU_ABI=…  HARDWARE=…  TYPE=…  FINGERPRINT=…  SDK_INT=…
gpu: libvulkan.so: instance api=… device=… vendorID=… deviceID=… driverName=…
egl: vendor=…  version=…  apis=…
gl: vendor=…  renderer=…  version=…
card: 0x8086:0xa7a0
gpu ids: reported 0x5143/0x43050a01 'Adreno (TM) 740'; the card is 0x8086:0xa7a0
houdini: …  native bridge=…  llndk.api_level=…
drm: Widevine: vendor=… version=… level=L3 (Widevine CDM)
session Widevine: opened | refused (…) | timed out after … ms
cpuinfo: … cpus model=… features=…
maps: host lines=… guest lines=… hostOnly=… guestOnly=… hostX86=… guestX86=…
native JNI: … -> CPU_ABI=…
reflective: ok -> CPU_ABI=…
unsafe: ok (…) -> CPU_ABI=…
restore: … -> CPU_ABI=…
props: 35 accepted, 0 rejected, of 35 asked; 12 of 12 absent properties are absent
enumeration: 0 of 122 enumerated properties say something about the port
area: ro.product.cpu.abilist=… [read_callback]
facts: files=7 opened=0 mapped=0
area facts: the area IS in this process's memory, and it holds 14 of the port's own values
policy: 15 of 15 of the port's own paths are hidden
the runner: the port's own exception: the policy hides it from every package …
port properties: 5 of 5 are present
verdict: THE IDENTITY IS WORKING
vulkan 1.0: the same question, asked with a Vulkan 1.0 instance, in its own process
```

The verdict is a **conjunction** of the identity's halves (the property table,
the enumeration, the area's files, the path policy and the Java level); the
port's own marks — its properties, its files, the area's **mapping** inherited
from the zygote — are reported on their own and are not part of it.

The native half also tries **every route a rewrite could take** on
`android.os.Build` and reports which one the runtime allows: a native JNI
`SetStaticObjectField`, a reflective `Field.set`, `jdk.internal.misc.Unsafe` and
a `VarHandle`. That is a different measurement per target SDK: Android 17
refuses reflective writes to static final fields in an app that targets API 37+
(the field is a *trusted final*), so the same probe is built twice, once for 36
and once for 37.

## Build

### What you need on the host

| what | why |
|---|---|
| `clang` | the ARM native library; any LLVM with the `aarch64`/`armv7a` Android targets |
| `python3.11` | the two copy checks (see below) |
| `zip`, `readelf`, `sha256sum` | packaging and the digest |
| `java` | runs the tree's `d8` and `apksigner` jars |
| an **AOSP tree** | the JDK, the SDK tools, `android.jar` and the JNI/Vulkan headers |

The AOSP tree is used only for its prebuilts — nothing is built out of it:

```
prebuilts/jdk/jdk21/linux-x86/bin/{javac,keytool}
prebuilts/sdk/tools/linux/bin/{aapt2,zipalign}
prebuilts/sdk/tools/linux/lib/{d8.jar,apksigner.jar}
prebuilts/sdk/36.1/public/android.jar
libnativehelper/include_jni/jni.h
external/vulkan-headers/include/vulkan/vulkan.h
```

Point the build at it with `AOSP_ROOT`:

```sh
export AOSP_ROOT=/path/to/aosp
```

If the tree is not given, the script looks for a directory named `android_17`
above itself and falls back to the port's own checkout.

### The two ABIs

The two builds are **the same app**: the Java half is the same code, and the
native half is the same C with a syscall layer built for the ISA it runs on —
arm64 puts the syscall number in `x8` and uses the AArch64 numbers, arm32's
EABI puts it in `r7` and uses the legacy numbers (plus `0x400000`).

```sh
# 64-bit ARM (arm64-v8a) -- the default
./build.sh --abi arm64-v8a --out out/arm64

# 32-bit ARM (armeabi-v7a)
./build.sh --abi armeabi-v7a --out out/armv7
```

`--out` may also be given as a bare argument (`./build.sh out/arm64`), and
`--abi=` works too. Each build prints the library's ELF header (`Machine:
AArch64` / `Machine: ARM`) and ends with the signed APK and its digest:

```
== the probe
-rw-r--r--. 1 you you  61960 Dec 25 09:59 out/arm64/probe-signed.apk
31da04891dd9e25714c2ed9309250fc89156571487ec0e9a0b01d3681d9200fd  out/arm64/probe-signed.apk
```

The digest changes on **every** build -- the APK is a zip, and a zip carries
its files' timestamps -- so the build prints it for exactly that reason: a
probe that was built and not compared is a probe nobody knows which build it
was. The digests of the published builds are on the
[releases page](https://github.com/SGNight/aopc-build-tester/releases).

The APK carries the library under `lib/<abi>/libaopcprobe.so`
(`lib/arm64-v8a/…`, `lib/armeabi-v7a/…`) — that is what makes the package an
ARM app — and the file name stays `probe-signed.apk` in both builds.

**The 32-bit build is verified as a build, not as a run.** The AOPC-A17 port
registers the native bridge for **arm64 guests only**
(`/etc/aopc/arm64_exe`, `arm64_dyn` in `libnb/etc/init/init.libnb.rc`), so the
armv7a APK is for a **real 32-bit ARM device**; on the port it would install as
a 32-bit app with no 32-bit bridge behind it.

### The target SDK

```sh
TARGET_SDK=37 ./build.sh --abi arm64-v8a --out out/arm64-sdk37
```

The manifest carries the target SDK (the runtime reads the manifest), so the
build rewrites it rather than overriding it on the command line. SDK 37 is the
question *"can an app on this port write `Build.CPU_ABI` at all"*, and the
answer differs from 36.

### The two copy checks

The app carries its own copy of the port's path list and property table,
because it cannot read the port's (the files are root's and `/proc/aopc/policy`
is 0600). A stale copy is a hole in both directions: a name the table hides and
the tester does not ask about is a name the report never mentions, and a name
the tester asks that the table does not carry is a name measured against a
value nobody holds. So `check-policy-copy.py` and `check-identity-copy.py`
compare the app's copies against the port's own files and **fail the build** when
they are stale.

Outside the port's tree those files are absent, and the checks are skipped with
a warning:

```
   warn: no …/identity/policy.paths, so the copy is not checked
```

## Install and run

```sh
adb install -r out/arm64/probe-signed.apk
adb shell am start -n aopc.osarch.probe/.ProbeActivity
adb logcat -d -s AOPC-OSARCH:I
```

The report is on the screen and in the log; the log is the machine-readable
half, and the verdict line (`verdict: …`) is what a script reads.

**The keystore.** It lives **next to `build.sh`** (`keystore.jks`, git-ignored)
and it is generated on the first build if it is missing. It has to live
outside the output directory: the output is wiped at the start of every build,
and a fresh keystore means a fresh signature, which the device refuses as an
update of an installed package (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). A clone
of this repository gets **its own key**, so the first install on a device that
already has a differently-signed copy of the package needs an uninstall first.
Set `PROBE_KEYSTORE` to point the build at a key of your own.

**Armed packages (on the AOPC-A17 port).** The identity and the path policy are
per *armed* package, and "armed" means the package name is on the port's app
list (`/data/aopc/identity/identity.apps`). The tester is on the shipped list
as the port's own app, so a build that lands on the port is armed already. An
unarmed tester measures the host and reports a false failure.

**The touches it receives.** The probe logs every touch it is given
(`dispatchTouchEvent`, label `touch:`), which is how a key mapper's movement is
measured on the device: the mapper's engine injects the touches and the probe is
the game that receives them.

```text
touch: action=0 pointers=1 p0=207,870
touch: action=1 pointers=1 p0=207,870
```

**The maps.** The probe reads `/proc/self/maps` twice in the same process and
compares the two readings — the whole file, not the first 40 lines, because the
x86 layer is far below them. The readings are **saved as files** rather than
dumped into logcat (a maps file is a quarter of a megabyte):

```
maps host:      /data/user/0/aopc.osarch.probe/files/maps-host.txt (N line(s))
maps guest:     /data/user/0/aopc.osarch.probe/files/maps-guest.txt (N line(s))
maps compared:  host lines=… guest lines=… hostOnly=… guestOnly=… hostX86=… guestX86=…
```

`adb pull /data/user/0/aopc.osarch.probe/files/maps-host.txt`.

## The repository

| file | what it is |
|---|---|
| `build.sh` | the build: the tree's own JDK and SDK tools, the ARM library with the host clang, the signed APK with its **digest** |
| `probe.c` | the native half: the ARM marker library (no libc, no dependencies) that reads **and writes** `android.os.Build` through JNI, that runs the anti-cheat's own three x86 scans, and that reads the property area the raw way |
| `src/aopc/osarch/probe/ProbeActivity.java` | the Java half: the report, the DRM questions, the Vulkan instance |
| `src/aopc/osarch/probe/Vulkan10Activity.java` | the second process, for the Vulkan 1.0 question |
| `check-policy-copy.py`, `check-identity-copy.py` | the two copy checks |
| `AndroidManifest.xml` | the app's manifest; the build rewrites the target SDK in it |
| `Android.bp`, `aopc-build-tester.mk` | the port's staging recipe — for the AOPC-A17 tree only |
| `PORT-RECORD.md` | the port's own long-form record: the measurements, the dates, and the traps. Its links point into the AOPC-A17 tree, so they resolve only there |
| `AGENTS.md` | the same tree's short agent guide to the app: what it is, the files, the build, and the traps |

## Releases

The published builds are on the
[releases page](https://github.com/SGNight/aopc-build-tester/releases): one APK
per ABI, named `AOPC-Build-Tester-arm64-v8a.apk` and
`AOPC-Build-Tester-armeabi-v7a.apk`.

They are signed with the project's **test key** (a self-signed certificate,
`CN=osarch probe`), which is deliberately **not** in this repository: it is a
binary and it is a key. The build script generates one on first use, so a
clone builds an APK with its own signature -- and a differently signed package
cannot be installed over another one, so an upgrade needs an uninstall first.

## Licence

MIT — see [LICENSE](LICENSE).

The code here is the port's own original work: it uses only the public NDK
headers (`<jni.h>`, `<vulkan.h>`) and carries no AOSP-derived source, so the app
carries its own licence rather than the port's.

The surrounding **AOPC-A17 port** (the tree this app lives in) is Apache-2.0; the
MIT licence covers **this directory only**.
