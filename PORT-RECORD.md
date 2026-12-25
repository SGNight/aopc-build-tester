# AOPC Build Tester — the port's own record

**This is the port-side record**: the measurements, the dates and the traps, in the
words the AOPC-A17 tree uses. It lives beside the app's standalone
[`README.md`](README.md), which is the one that travels: everything below points
into the port's own tree (`../docs/…`), so those links resolve there and only
there.

---

An **arm64 APK**, labelled **"AOPC Build Tester"**, that prints what an app sees: the `os.arch`
question the tester was built for, the Java level the port's tree rewrites, the GPU's own
identity as the driver answers it, and the translator that is running the app — all in the
process a game actually runs in.

**It is the port's own instrument**, and it lives at the top of the tree, next to the other two
apps (`aopc-ui/`, `aopc-keymapper/`): `aopc-build-tester/`. It used to sit under
`docs/games-debugging/scripts/osarch-probe/`, which was a documentation folder and the wrong
home for an app with a build of its own.

## The files

| file | what it is |
|---|---|
| `build.sh` | builds the arm64 APK with the tree's own JDK and SDK tools, and prints the signed APK's **digest** |
| `probe.c` | the native half: the arm64 marker library (no libc, no dependencies) that reads **and writes** `android.os.Build` through JNI, and that runs the anti-cheat's own three x86 scans |
| `src/aopc/osarch/probe/ProbeActivity.java` | the Java half: the report, the DRM questions, the Vulkan instance |
| `src/aopc/osarch/probe/Vulkan10Activity.java` | the second process, for the Vulkan 1.0 question |
| `AndroidManifest.xml`, `keystore.jks` | the app's own manifest and the key it is signed with |

## Why an arm64 app

`os.arch` is the JVM property `System.getProperty("os.arch")`. ART overrides it **only** when
the native bridge is initialised, and the bridge is initialised **only for an app whose ISA is
not the runtime's** (`art/runtime/runtime.cc:1282`, reached from
`art/runtime/native/dalvik_system_ZygoteHooks.cc:428`).

So an **x86_64** app — launcher3, systemui — never asks the bridge and keeps `uname()`'s
answer. That is the *correct* answer for it, and measuring there says nothing about a game.

A game is an **arm64** app: it is installed as `arm64-v8a` and the zygote forks it with the ARM
guest ISA. To measure one, the APK needs an arm64 native library — an APK without one is an
x86_64 app here. `probe.c` is that library: a marker, with no dependencies at all.

## Build and run

```sh
./build.sh                            # -> /tmp/aopc-osarch-probe/probe-signed.apk, with its digest
adb install -r /tmp/aopc-osarch-probe/probe-signed.apk
adb shell am start -n aopc.osarch.probe/.ProbeActivity
adb logcat -d -s AOPC-OSARCH:I
```

The build needs nothing from the host but `clang` (for the arm64 marker library): the JDK, the
SDK tools (`aapt2`, `d8`, `apksigner`, `zipalign`) and `android.jar` all come out of the tree.
The `d8` and `apksigner` **wrappers** in `prebuilts/sdk/tools/linux/bin` look for their jar one
level up and do not find it, so the script runs them as the java tools they are.

## The touches it receives

The probe logs every touch it is given, in `dispatchTouchEvent`, with the label
`touch:`:

```
touch: action=0 pointers=1 p0=207,870
touch: action=1 pointers=1 p0=207,870
```

`action` is the masked action (0 is down, 1 is up, 2 is a move) and `p0` is the first
pointer's place on the screen. The event is logged in `dispatchTouchEvent` and not in
`onTouchEvent`, because the probe has a view of its own and a view that consumes the
touch would keep the activity from being asked.

It is how the **key mapper's** movement is measured on the device: the mapper's engine
injects the touches, the probe is the game that receives them, and the line says where
the touch was. A stick that slides shows a down at the middle of the stick and a run of
moves on the way out to the arm; a stick that teleports shows a down on the arm and
nothing in between.

## Measuring it the way a game is measured

**The app has to be ARMED**, and armed means: its package name is on the port's **app list**
(`/data/aopc/identity/identity.apps`). The zygote's child arms **itself** with the identity
before the app's first instruction, and the kernel's path policy follows the same list. The
tester is on the shipped list as the port's own app, so a build that lands on the port is armed
already.

```sh
adb shell cat /data/aopc/identity/identity.apps | grep aopc.osarch.probe
adb shell am force-stop aopc.osarch.probe
adb shell am start -n aopc.osarch.probe/.ProbeActivity
```

**No uid anywhere.** The retired `aopc-spoof` module matched apps by uid, and the uid moved on
every reinstall — that whole dance is gone with the module (2026-12-07). What decides it now is
the **package name**, and the name does not move.

**An unarmed tester measures the host** and reports a false failure: the identity is per armed
package, so the properties come back as the port's own. That is the first thing to check when the
report says the identity is not working.

## What it prints

```
before: CPU_ABI=…  CPU_ABI2=…  SUPPORTED_ABIS=[…]  SUPPORTED_64_BIT_ABIS=[…]
        os.arch=…  uname.machine=…  os.name=…  os.version=…
        uname.sysname=…  uname.release=…
        TYPE=…  SDK_INT=…  FINGERPRINT=…  HARDWARE=…  MODEL=…
        cpuinfo=…  uname_m=…  bridge=…
jni before: CPU_ABI=…  HARDWARE=…  TYPE=…  FINGERPRINT=…  SDK_INT=…
gpu: libvulkan.so: instance api=… device=… vendorID=… deviceID=…
     driverVersion=… driverID=… driverName=… driverInfo=…
egl: vendor=…  version=…  apis=…
gl: vendor=…  renderer=…  version=…
card: 0x8086:0xa7a0
gpu ids: reported 0x5143/0x43050a01 'Adreno (TM) 740'; the card is 0x8086:0xa7a0
         -> NOT this machine's card; the GL renderer says 'Adreno (TM) 740' -> the same GPU
houdini: …  native bridge=…  llndk.api_level=…
drm: Widevine: vendor=… version=… level=L3 (Widevine CDM)
ClearKey: …
session Widevine: opened | refused (…) | timed out after … ms
session ClearKey: …
cpuinfo: … cpus model=… features=…
maps: host lines=… guest lines=… hostOnly=… guestOnly=… hostX86=… guestX86=…
native JNI: … -> CPU_ABI=…
reflective: ok -> CPU_ABI=…
unsafe: ok (…) -> CPU_ABI=…
varhandle: …
restore: … -> CPU_ABI=…
final: CPU_ABI=…  os.arch=…  MODEL=…  HARDWARE=…
props: 35 accepted, 0 rejected, of 35 asked; 12 of 12 absent properties are absent
props that did not answer: …
enumeration: 0 of 122 enumerated properties say something about the port
enumerated properties that carry the port's marks: …
area: ro.product.cpu.abilist=… [read_callback]
guest area: /dev/__properties__/property_info: open=errno 2
facts: files=7 opened=0 mapped=0
guest area mem: the area is mapped in 59 place(s), the first at …
area facts: the area IS in this process's memory, and it holds 14 of the port's own values
policy: 15 of 15 of the port's own paths are hidden
policy that is still visible: …
the runner: the port's own exception: the policy hides it from every package …
the runner as this app sees it: /system/bin/houdini64 host=there armed=there -- the port's own exception
port properties: 5 of 5 are present
identity: in the tree: the zygote arms the packages on the app list …
verdict: THE IDENTITY IS WORKING
vulkan 1.0: the same question, asked with a Vulkan 1.0 instance, in its own process
```

**The identity's halves** are the lines above the verdict: the table's answers
(`props`), the enumeration (`enumeration`), the area's **files**
(`facts: files=… opened=… mapped=…`), the path policy (`policy`) and the
Java level (the `before:` line). The verdict is their conjunction, and it is
a line of the log so that a script can read it without a screen. The port's
own marks (`port properties`, the port's files and the listings, and the
area's **mapping** the app inherits from the zygote) are **not** part of it:
the identity does not claim them, and they are reported on their own.

**The app has to be ARMED** to measure anything: the identity and the path
policy are per armed package, so an unarmed tester measures the host and
reports a false failure. It is on the shipped app list now
(`android_17/device/aopc/aopc/identity/identity.apps`) as the port's own
app.

**What the app measures is its OWN armed view, not the games'.** The policy
arms a process by its **uid** first (`patches/linux/0022`), and a process the
uid names has its command line not read at all, so the shell the app spawns
under a game's name is still the app and the rules that apply are the app's
own. The **games' view is measured from the host**, where every package on
the app list is asked with its own uid: `tools/check-app-list-view.sh`. The
report's own label says so: `armed=` is the armed view, not the games'.

**The runner is the port's own exception.** The policy holds the translator's
runner (`/system/bin/houdini64`, and its new name `/system/bin/aopchd64`)
for this app alone, because the app runs it to read the translator's version.
It is not a leak and it is out of the leak count.

**One fact per line.** The label is what a script greps for; the value is the answer. The
lines that used to follow every write route — a whole snapshot of the same four fields,
once per route — are gone, and the maps comparison is one line of counts: the differing lines are in
`maps-diff.txt` in the app's own files directory.

## The DRM line

The app asks the framework's DRM service for a plugin: **Widevine** first, because that is what
a phone has, and the AOSP **ClearKey** one second, because that is what the port has when
Widevine is not installed. The panel shows the plugin that answered — its **vendor**, its
**version**, its **security level** and its **description** — in one line below the translator's
version; the report carries both answers.

The **level** is asked by the property's own name (`"securityLevel"`; the framework's constant
for it is `@hide`, so the app cannot use it), and it is the question that says **which CDM** is
behind the name: the port's answers **L3** (Google's "Rikers" software build, and the port says
so up front with `persist.drm.forcel3.enabled=1`), the phone's answers **L1**. A plugin that
refuses the question — the ClearKey one does — has no level to report, and the refusal is the
answer.

The question is asked **on its own thread** and the app waits **four seconds** for it. That is
not decoration: a DRM HAL that is declared in the VINTF manifest but has no service behind it
makes the framework's `AServiceManager_waitForService` wait for ever, and every `MediaDrm`
call in every app hangs with it. The app reports `no DRM answer in 4000 ms (the DRM HAL is
declared but not serving)` in red instead of wedging.

The **session** is a second question with a second bound, and it is the one that says whether
the DRM *works*: the plugin's properties say that it is there, a session says that it can do
its job. The report carries `Widevine: session=opened` / `session=refused (…)` / `session=timed
out after 4000 ms`, and the identity in the panel is never taken down by it.

The **gpu:** line is the GPU's own identity, read in this process: the seven
fields a Vulkan application reads, and then the two GL identities — the
platform loader's `eglQueryString` (always "Android", on every device) and
the driver's `glGetString` (the GPU's own name). The app reaches the GPU
stack the way a game does, through the native bridge: its own library asks
for `libvulkan.so` and `libEGL.so` with `dlopen`, and the bridge hands
over the ones that are really there.

The **card:** and **gpu ids:** lines are the **control**: the machine's own
graphics card, read out of the kernel (`/sys/class/drm/cardN/device/`), and
the reported vendor id and device id **against** it. A driver that reads its
ids out of the hardware answers with the hardware's; a driver that is told
what to say answers with the table's — and the card is what tells the two
apart. A phone's GPU is a platform device and has no PCI ids, so there the
line reads "no PCI ids". The Vulkan device name and the GL renderer are
compared as well: two answers to the same question, and a device whose two
answers disagree is a device whose answers were made up. The port and the
real phone, side by side, are in
`docs/codm/README.md` (in the AOPC-A17 port tree).

The **vulkan 1.0:** line is asked in a **process of its own** (`:vulkan10`),
because a 1.0 instance may not ask for a 1.1 command: the driver refuses it,
and the loader has to answer with the 1.0 data instead of calling a pointer it
never filled in (the page
`docs/codm/README.md` (in the AOPC-A17 port tree)).

`cpuinfo=` is the summary of `/proc/cpuinfo`, read **from Java**: the processor
count, the model and the features.  The file is the arm64 one the translator
serves the guest, so the model is the `Hardware` line it carries
(`Qualcomm Technologies, Inc SM8550`) and there is no `model name` line at all. `uname_m=` is what a **child process** answers when it is asked for the
machine (`uname -m`, run with `Runtime.exec`), or `(failed)` when the child cannot be
started or exits non-zero. `uname.sysname=` and `uname.release=` are the native
`uname()`'s own answers — the native side of the JVM's `os.name` and `os.version`,
which the VM fills from the same call.

The native half prints the same `Build` fields, read through JNI:

```
jni before: CPU_ABI=…  CPU_ABI2=…  HARDWARE=…  TYPE=…  FINGERPRINT=…  SDK_INT=…  SUPPORTED_ABIS=[…]
```

and then it measures the **`Build.CPU_ABI` leak** and tries every route a patch could take:

```
before:          the values the zygote handed down
jni before:      the same values, read through JNI -- the way the detector reads them
native JNI write:   SetStaticObjectField, from the probe's own arm64 library
after native:    the values, read from Java AND from JNI
native restore:  back to x86_64, so the Java routes are measured on their own
reflective Field.set / unsafe / varhandle
```

The native half (`probe.c`) reads **and writes** `android.os.Build` through JNI — the field id
and the value, nothing else — and it links with `-nostdlib` (no libc dependency at all), so it
loads under the translator as it is. It is built against the tree's own
`libnativehelper/include_jni/jni.h`, with `-ffreestanding`: without it clang looks for the
**host's** glibc headers, which are x86_64's.

`bridge=` is the useful one: it says whether the bridge is in `/proc/self/maps`,
i.e. whether ART initialised it **in this process** — the precondition for the
whole `os.arch` story.  It reads `not yet (the first native call initialises it)`
in the first snapshot, because the snapshot is taken before any native call has
run, and it names the guest's own `/system/lib64/arm64/libnativebridge_lazy.so`
in the final one.  The translator itself is never in the list: the module's maps
filter drops the x86 lines, which is the point of that filter.

## The maps, read from both sides

The probe reads `/proc/self/maps` **twice in the same process** and compares the two readings:

```
maps host:      /data/user/0/aopc.osarch.probe/files/maps-host.txt (N line(s))
maps guest:     /data/user/0/aopc.osarch.probe/files/maps-guest.txt (N line(s))
maps compared:  host lines=… guest lines=… hostOnly=… guestOnly=… hostX86=… guestX86=…
                --- only the host sees these (N) ---
                --- only the guest sees these (N) ---
```

The two readings are **saved as files** rather than dumped into logcat: a maps file is a quarter of
a megabyte and the probe reads it twice, so logging both would put half a megabyte into logcat on
every run -- noise for something the comparison below already reduces. The paths are in the log,
and the files are pulled with
`adb pull /data/user/0/aopc.osarch.probe/files/maps-host.txt`.

* `hostX86` and `guestX86` count the lines that name the **x86 layer** (`x86_64`, `houdini`,
  `libnb`) — the translator, the native bridge and the x86_64 ART cache.
* `hostOnly` and `guestOnly` are the mappings one side has and the other does not.
* `lines=` counts the **distinct mapping lines** of a reading. A reading ends with a newline, so
  splitting it on newlines used to leave an empty line at the end, and the count was one too high;
  the empty line is dropped now.

**The whole file is read, not the first 40 lines.** The first 40 lines of a maps file are the
anonymous mappings and the ART cache: they name no library at all, and the x86 layer is far below
them — a reading cut at 40 lines cannot see the thing the measurement is about.

The two readings are **not the same file**: the translator hands the guest its own view, in which
every arm64 library appears twice — once under its **apex** path (`/apex/com.android.runtime/…`,
which is what a phone shows) and once under the port's `/system` path.

The result and what it means for the anti-cheat are in
`docs/codm/data/anticheat-groundwork.md` (in the AOPC-A17 port tree).

## The result, measured 2026-11-23

Without the module: `os.arch=aarch64`, `uname.machine=x86_64`,
`bridge=/system/lib64/libhoudini.so,/system/lib64/libnb.so`.

With the module armed: `os.arch=aarch64`, `uname.machine=aarch64`, `bridge=absent`, and
`Build.CPU_ABI=arm64-v8a` / `Build.SUPPORTED_ABIS=[arm64-v8a, armeabi-v7a, armeabi]` —
the module writes the ART fields in the app process itself (its own `[abi]` line), so
the values are the phone's. The values that were still wrong earlier the same day
(`CPU_ABI=x86_64`, `SUPPORTED_ABIS=[x86_64, arm64-v8a]`) are the ones that rewrite
fixed; the subject is
`docs/codm/README.md` (in the AOPC-A17 port tree).

**The leak, from the detector's own read path** (the probe's JNI reader), **before** the
module's ABI rewrite — the same measurement the earlier round recorded:

```
jni before: CPU_ABI=x86_64 CPU_ABI2=arm64-v8a HARDWARE=kalama SUPPORTED_ABIS=[x86_64,arm64-v8a]
```

**The routes**, measured twice — the same code, built for `TARGET_SDK=36` and `TARGET_SDK=37`,
because the port's own SDK is 37 and the restriction on reflective writes depends on it:

| route | target SDK 36 | target SDK 37 |
|---|---|---|
| native JNI `SetStaticObjectField` | works | **works** |
| reflective `Field.set` | works | **`IllegalAccessException`** |
| `jdk.internal.misc.Unsafe` | works | **works** |
| `VarHandle` | `UnsupportedOperationException` | `UnsupportedOperationException` |

After the native write, the **JNI reader sees the new value** — the field is one slot and both
readers see it:

```
after native: java=CPU_ABI=arm64-v8a CPU_ABI2= SUPPORTED_ABIS=[arm64-v8a, armeabi-v7a, armeabi]
              jni=CPU_ABI=arm64-v8a CPU_ABI2= HARDWARE=kalama SUPPORTED_ABIS=[arm64-v8a,armeabi-v7a,armeabi]
```

## What the app sees, next to what the native side says

The probe reads every value **twice** — from Java and from the native side, in the same
process — and the table of the two answers is
`docs/games-debugging/data/port-java-vs-native.md` (in the AOPC-A17 port tree). Ten of the
eleven values agree; the one that does not is `uname -m` from a **child process**, which
is the module's native layer's business and not a framework hook point. That page carries
the captured lines and the digests of the three config copies the probe has to be armed
in.

**A note on the keystore:** it lives **next to this script** (`keystore.jks`, git-ignored), and it
has to live **outside the output directory** — the output is wiped at the start of every build,
and a fresh keystore means a fresh signature, which the device refuses as an update of an
installed package (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). **The keystore is the only thing that
makes `adb install -r` work**, so when it was lost and rebuilt, the probe had to be uninstalled
first — and a reinstall gives the app a **new uid**, which is the uid the config has to name.

**It was in `/tmp`, and that was a trap:** `/tmp` does not survive a reboot, the reboot
regenerated the key, and the rebuilt probe could no longer be installed over the installed one —
`INSTALL_FAILED_UPDATE_INCOMPATIBLE` again, now because the **signatures differ** and not because
the package was missing. The key now sits beside the script, so a rebuild installs over the
installed probe.

## The property AREA, read the way a native check reads it

The app asks every property **twice** now. Once through `__system_property_get` -- the path the
port's identity hook answers, so it is the identity table's value. And once through
`__system_property_find` + `__system_property_read_callback` -- the path the hook does **not**
answer, because the translator walks the shared property AREA, which is the image's. The names
are `AREA_NAMES` in `ProbeActivity.java`, the native half is `nativePropsArea()` in
`probe.c`, and the answer comes back as `name=value [read_callback]` lines under the `area:`
note.

Measured on the port (2026-12-08, an armed arm64 guest): the `get` path answers the identity
table (**35 of 35**) and the **area** path answers the port's **own** values --
`ro.product.cpu.abilist=x86_64,arm64-v8a`, `ro.build.type=userdebug`, `ro.debuggable=1`. The
page is
`docs/codm/README.md` (in the AOPC-A17 port tree).

## The area, mapped by the GUEST itself

Two more lines, and they are the **raw** route: the property API is hooked,
but the area is a **file**, and a file can be opened and mapped without the
API ever being asked.

* `nativeGuestPropArea()` -- the **guest** opens each file under
  `/dev/__properties__`, maps it, and walks the area (bionic's own trie
  walk, ported from `prop_area.cpp`) to read the properties out of the
  mapping. The file names come from the master file (`property_info`,
  which holds every context's name as a plain string), because the
  directory is `0711`: an app may search it and open files in it, and not
  read it. When the master file is hidden -- which is what the port's path
  policy does -- the probe falls back to the six contexts the decisive
  names live in.
* `nativeGuestAreaMem()` -- the area's **mappings**, read by address: the
  guest's own `/proc/self/maps` and the guest's own `/proc/self/mem`. A
  path policy hides a **path**; a mapping inherited from the zygote is not
  a path, so this is the route the policy does not reach.

The lines are `guest area:` and `guest area mem:`. The measurement, and
the rule that closes the first one, are in
`docs/codm/README.md` (in the AOPC-A17 port tree).
