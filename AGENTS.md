# AGENTS.md

The AOPC Build Tester, in the words an agent needs. The long version is
[`PORT-RECORD.md`](PORT-RECORD.md) (the port's own record, with the measurements
and the dates); [`README.md`](README.md) is the standalone one that goes with the
MIT licence, for a reader outside this tree. This is the short one: what the app
is, how to build and run it, and the traps that cost the most time.

## What it is

An **ARM APK** (arm64-v8a or armeabi-v7a) that runs in the port's *guest* and prints what an app sees there:
the identity (the properties, the area, the enumeration, the path policy, the Java
level), the GPU's own identity, the translator's answers, the DRM half, and the
anti-cheat's own three x86 scans.

It is the port's **instrument**, not an app for people: it answers "what does the
game see?" with a number, and its verdict line is in the log so a script can read it
without a screen.

## The files

| file | what it is |
|---|---|
| `build.sh` | the build: the tree's own JDK and SDK tools, the ARM library with the host clang, and the signed APK with its **digest**; `--abi arm64-v8a` or `--abi armeabi-v7a` picks the ISA |
| `probe.c` | the native half: reads **and writes** `android.os.Build` through JNI, and runs the three x86 scans |
| `src/aopc/osarch/probe/ProbeActivity.java` | the report and the DRM questions |
| `src/aopc/osarch/probe/Vulkan10Activity.java` | the second process, for the Vulkan 1.0 question |
| `PORT-RECORD.md` | the port's own long-form record: the measurements, the dates, the traps |
| `LICENSE` | the MIT licence the app ships under |

## Build and run

```sh
./build.sh                                  # -> /tmp/aopc-osarch-probe/probe-signed.apk
adb install -r /tmp/aopc-osarch-probe/probe-signed.apk
adb shell am start -n aopc.osarch.probe/.ProbeActivity
adb logcat -d -s AOPC-OSARCH:I            # the whole report
```

## The touches it receives

The probe logs every touch it is given (`dispatchTouchEvent`, the label `touch:`), and
that is how the key mapper's movement is measured on the device: the probe is the game
that receives the engine's injected touches. A script greps `touch:` out of the log.

## The traps

* **An unarmed tester measures the host** and reports a false failure. The identity
  and the path policy are per *armed* package, and "armed" means the package name is
  on the port's app list (`/data/aopc/identity/identity.apps`). The tester is on the
  shipped list; a build that landed on the port is armed already.
* **The tester measures its OWN armed view, not the games'.** The policy arms a
  process by its **uid** first (`patches/linux/0022`), and a process the uid names
  has its command line **not read at all**; the tester's uid is armed, so a shell it
  spawns under a game's *name* is still the tester, and the rules that apply are the
  tester's own. The **games' view is the host's job**: `tools/check-app-list-view.sh`
  asks every package on the app list with **its own uid** and its own name.
* **The runner is the port's own exception, not a leak.** The policy holds
  `/system/bin/houdini64` (and its new name `/system/bin/aopchd64`) for the tester
  alone, because the tester runs it to read the translator's version. It is out of
  the leak count and it has its own line in the report.
* **The app carries its own copy of the port's path list** (it cannot read the
  port's: the file is root's and `/proc/aopc/policy` is 0600), and the copy is
  checked against the port's own file at build time by
  `aopc-build-tester/check-policy-copy.py`. A stale copy fails the build.
* **The report is one fact per line**: the label is what a script greps for, the value
  is the answer. Do not fold two facts into one line.
* **The maps are saved as files**, not logged: `maps-host.txt`, `maps-guest.txt` and
  `maps-diff.txt` in the app's own `files/` directory. A maps file is a quarter of a
  megabyte and the tester reads it twice.
* **`build.sh` builds for the target SDK that matters.** Android 17 refuses reflective
  writes to static final fields in an app that targets API 37+ (the field is a "trusted
  final"), so `TARGET_SDK=37` is a *different measurement*, not a rebuild.
* **The native half links with `-nostdlib`** and is built against the tree's own
  `libnativehelper/include_jni/jni.h` with `-ffreestanding`: without that clang looks
  for the **host's** glibc headers, which are x86_64's.
* **The verdict is a conjunction**: the identity's halves are the lines above it, and
  the port's own marks (the port's properties, the port's files, the area's mapping
  inherited from the zygote) are reported on their own and are **not** part of it.

## Where the record is

* The game's side of it: `docs/codm/README.md` (in the AOPC-A17 port tree) — the single
  CODM page, with the anti-cheat's rules and what killed the game.
* The dated record: `docs/log.md` (in the AOPC-A17 port tree).
