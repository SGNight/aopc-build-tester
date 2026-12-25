// SPDX-License-Identifier: MIT
/*
 * The os.arch / Build.CPU_ABI probe, as a REAL ARM app.
 *
 * The first measurement of os.arch on this port was taken in launcher3 and
 * systemui -- two x86_64 apps.  That is the wrong place to look: ART only
 * initialises the native bridge for an app whose ISA is not the runtime's
 * (art/runtime/runtime.cc:1282), so an x86_64 app never gets os.arch from
 * the bridge and keeps uname()'s answer.  A game is an arm64 app, it runs
 * through the translator, and it is the one that has to be measured.
 *
 * So this is an arm64 app: the APK carries an arm64 native library, installd
 * picks arm64-v8a as the primary ABI, and the zygote forks the process with
 * the ARM guest ISA.
 *
 * It prints:
 *
 *   os.arch          the JVM property a game reads
 *   uname.machine    the same property, read natively (the host's answer)
 *   CPU_ABI          the ABI the app was installed for
 *   maps             whether libnb.so and libhoudini.so are in this process
 *
 * and, since 2026-11-23, the values the layered-spoofing plan compares:
 * the identity the app sees (Build.TYPE, SDK_INT, FINGERPRINT, MODEL,
 * HARDWARE), the JVM's own answers (os.name, os.version), the cpuinfo the
 * app reads for itself, and what a CHILD process says when it is asked for
 * the machine.
 *
 * and then it MEASURES THE LEAK: android.os.Build's static fields are filled
 * in by the zygote, before the app process exists, so no property table can
 * reach them.  The probe tries every route a patch could take and reports
 * what each one did:
 *
 *   1. a native JNI write (SetStaticObjectField) -- what a native module
 *      in the app process would do,
 *   2. a reflective write (Field.set),
 *   3. an Unsafe write (sun.misc.Unsafe / the internal unsafe),
 *   4. a VarHandle write.
 *
 * Each route is read back twice: from Java, and from the native side -- the
 * way the detector reads it (ACE names "android/os/Build" together with
 * HARDWARE, CPU_ABI and CPU_ABI2 in one function).
 */
package aopc.osarch.probe;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaDrm;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.hardware.input.InputManager;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.system.Os;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

public class ProbeActivity extends Activity {
    private static final String TAG = "AOPC-OSARCH";

    /** The value a real arm64 phone reports. */
    private static final String PHONE_ABI = "arm64-v8a";

    /** The device the port claims to be, and the GPU it claims to have. */
    private static final String PHONE_DEVICE = "SM-X910";
    /**
     * Samsung's own codenames.
     *
     * <p>The model code is the MODEL, and a Samsung fingerprint does not carry
     * it: the fingerprint names the product and the device, and those are
     * {@code gts9uwifixx} and {@code gts9uwifi}.  A fingerprint that carried
     * the model code was never a Samsung one.
     */
    private static final String PHONE_PRODUCT = "gts9uwifixx";
    private static final String PHONE_CODENAME = "gts9uwifi";
    private static final String PHONE_GPU = "Adreno";

    /**
     * The properties the port's identity carries, and what they have to
     * answer.
     *
     * The app asks for them through the same call the module hooks, so what
     * comes back is what the app is TOLD -- and comparing it with the
     * expectation says whether the spoof reached this process.
     *
     * The table is the port's own identity, the same one the module's config
     * carries, so the app carries its own copy of it: the module's config is
     * root's, and the module's LOG is hidden from the app on purpose (a game
     * must not find "aopc-spoof.log" in its own directory), so the count
     * below is the app's own and not the module's.
     */
    private static final String[][] IDENTITY = {
            {"ro.product.model", "SM-X910"},
            {"ro.product.name", "gts9uwifixx"},
            {"ro.product.device", "gts9uwifi"},
            {"ro.product.brand", "samsung"},
            {"ro.product.manufacturer", "samsung"},
            {"ro.product.board", "kalama"},
            {"ro.hardware", "qcom"},
            {"ro.boot.hardware", "qcom"},
            {"ro.board.platform", "kalama"},
            {"ro.soc.manufacturer", "QTI"},
            {"ro.soc.model", "SM8550-AC"},
            {"ro.hardware.egl", "adreno"},
            {"ro.hardware.vulkan", "adreno"},
            {"ro.build.fingerprint",
                    "samsung/gts9uwifixx/gts9uwifi:17/CP2A.260605.016/X910XXU6FZK2:user/release-keys"},
            {"ro.build.flavor", "gts9uwifixx-user"},
            {"ro.build.description",
                    "gts9uwifixx-user 17 CP2A.260605.016 X910XXU6FZK2 release-keys"},
            {"ro.build.version.incremental", "X910XXU6FZK2"},
            {"ro.build.id", "CP2A.260605.016"},
            {"ro.build.display.id", "CP2A.260605.016"},
            {"ro.build.type", "user"},
            {"ro.build.tags", "release-keys"},
            {"ro.build.host", "SWSD10180"},
            {"ro.build.product", "gts9uwifi"},
            {"ro.build.id", "CP2A.260605.016"},
            {"ro.build.version.incremental", "X910XXU6FZK2"},
            {"ro.build.version.oneui", "90000"},
            {"ro.build.version.sdk_full", "37.0"},
            {"ro.build.version.base_os",
                    "samsung/gts9uwifi/gts9uwifi:16/BP4A.251205.006/X910XXU6EZE3:user/release-keys"},
            {"ro.product.vendor.device", "gts9uwifi"},
            {"ro.system.build.version.incremental", "X910XXU6FZK2"},
            {"ro.vendor.build.version.incremental", "X910XXU6FZK2"},
            {"ro.build.version.release_or_codename", "17"},
            {"ro.build.version.codename", "REL"},
            {"ro.product.first_api_level", "33"},
            {"ro.board.first_api_level", "33"},
            {"ro.display.series", "Samsung Galaxy Tab S9 Ultra"},
            {"ro.product.cpu.abi", "arm64-v8a"},
            {"ro.product.cpu.abilist", "arm64-v8a,armeabi-v7a,armeabi"},
            {"ro.product.cpu.abilist64", "arm64-v8a"},
            {"ro.product.cpu.abilist32", "armeabi-v7a,armeabi"},
            {"ro.crypto.state", "encrypted"},
            {"ro.crypto.type", "file"},
            {"ro.crypto.metadata.enabled", "true"},
            {"ro.crypto.fs_crypto_blkdev", "/dev/block/by-name/userdata"},
            {"ro.boot.veritymode", "enforcing"},
            // The BOOT STATE, as a phone answers it (measured against a
            // real POCO 23049PCD8I over USB, 2026-12-18).
            //
            // The anti-cheat reads these three together to answer "is this
            // device rooted", and the port's kernel is unlocked -- which is
            // what KernelSU is -- so the third of them did not exist at all
            // and the read came back empty where a phone answers "locked".
            // The first two were already right.
            {"ro.boot.flash.locked", "1"},
            {"ro.boot.verifiedbootstate", "green"},
            {"ro.boot.vbmeta.device_state", "locked"},
            // The BOOT REASON.  The port's own answer after an adb reboot
            // is "reboot,shell", and the word says what ro.debuggable=1
            // says: a shell asked for the reboot.  The phone says "reboot,".
            {"ro.boot.bootreason", "reboot,"},
            {"sys.boot.reason", "reboot,"},
            // The kernel's own name, read through the property service.
            // os.version is the property layer's answer for the string
            // the kernel serves in uname() and in osrelease, and
            // ro.kernel.version is its major.minor.
            {"os.version", "6.6.75-android17-11-00034-g8f3c1d9a2b-ab12345678"},
            {"ro.kernel.version", "6.6"},
    };

    /**
     * The class against the table.
     *
     * The table answers the PROPERTY reads.  The framework fills
     * android.os.Build's fields in the ZYGOTE, before the app process
     * exists, so the class and the table can say different things about the
     * same fact: the zygote's value is the HOST's -- the build machine's
     * name, the port's own build date, "unknown" for a radio the port does
     * not have, "I am a preview platform" for a platform that is one.
     *
     * The port's patch rewrites the fields in the app's own process, out of
     * the same table, so the two cannot differ.  This list is the check
     * that says so: each field against the property the table answers for
     * it.  The kind is empty for a string, "millis" for Build.TIME (the
     * field is in milliseconds, the property in seconds).
     */
    private static final String[][] BUILD_VS_TABLE = {
        {"Build.MODEL", "ro.product.model", String.valueOf(Build.MODEL), ""},
        {"Build.DEVICE", "ro.product.device", String.valueOf(Build.DEVICE), ""},
        {"Build.BRAND", "ro.product.brand", String.valueOf(Build.BRAND), ""},
        {"Build.MANUFACTURER", "ro.product.manufacturer", String.valueOf(Build.MANUFACTURER), ""},
        {"Build.PRODUCT", "ro.product.name", String.valueOf(Build.PRODUCT), ""},
        {"Build.BOARD", "ro.product.board", String.valueOf(Build.BOARD), ""},
        {"Build.HARDWARE", "ro.hardware", String.valueOf(Build.HARDWARE), ""},
        {"Build.FINGERPRINT", "ro.build.fingerprint", String.valueOf(Build.FINGERPRINT), ""},
        {"Build.TAGS", "ro.build.tags", String.valueOf(Build.TAGS), ""},
        {"Build.TYPE", "ro.build.type", String.valueOf(Build.TYPE), ""},
        {"Build.DISPLAY", "ro.build.display.id", String.valueOf(Build.DISPLAY), ""},
        {"Build.HOST", "ro.build.host", String.valueOf(Build.HOST), ""},
        {"Build.RADIO", "gsm.version.baseband", String.valueOf(Build.RADIO), ""},
        {"Build.TIME", "ro.build.date.utc", String.valueOf(Build.TIME), "millis"},
        {"Build.VERSION.PREVIEW_SDK_INT", "ro.build.version.preview_sdk",
                String.valueOf(Build.VERSION.PREVIEW_SDK_INT), ""},
    };

    /** The Build fields that disagree with the identity table. */
    private int buildMismatches;

    /**
     * The properties that must NOT be there at all.
     *
     * These are the ones an emulator-detection reads, and a real phone does
     * not have them: the USB configuration a phone writes when it is plugged
     * into a PC, and the native bridge's own switch.  A property that is
     * there and is empty still tells a reader that asked for the descriptor
     * that the property EXISTS, so the table has to say "not there" and not
     * "empty" -- and the check is therefore a find(), not a get().
     */
    private static final String[] ABSENT_MARKS = {
            // The SM-X910 is the Wi-Fi model: no modem, no SIM slot, no
            // radio, and so none of the telephony properties.  A tablet that
            // reports a baseband and a carrier is a combination no SM-X910
            // ever shipped in.
            "gsm.operator.alpha",
            "gsm.operator.numeric",
            "gsm.version.baseband",
            "ril.limit_service_mnc",
            "ril.mcc.mnc0",
            "ril.mcc.mnc1",
            "ro.baseband",
            "ro.arch",
            "ro.bionic.arch",
            "ro.bionic.2nd_arch",
            "ro.build.uuid",
            "ro.dalvik.vm.isa.arm",
            "ro.dalvik.vm.isa.arm64",
            "ro.enable.native.bridge.exec",
            "dalvik.vm.isa.x86.features",
            "dalvik.vm.isa.x86.variant",
            "dalvik.vm.isa.x86_64.features",
            "dalvik.vm.isa.x86_64.variant",
            // The port's own GRALLOC is NOT here, and it cannot be: the
            // name is the ROUTE the graphics stack takes (hw_get_module
            // finds mapper.<ro.hardware.gralloc>, and this port ships only
            // mapper.minigbm.so), so hiding it gave the game's Vulkan a
            // NULL device and the game died in three seconds.  Measured on
            // the live port, 2026-12-18.  It is a port's own MARK instead.
            "persist.sys.usb.config",
            "init.svc_debug_pid.adbd",
            "ro.boottime.adbd",
            "ro.recovery.usb.adb.pid",
            // The port's own adb listens on 33445 and the property says so.
            // The anti-cheat's adb check (sub_2C318C) reads this name and,
            // if it reads a number, looks for a shell-owned connection on
            // that port -- which the port's own adb link is.  The table
            // hides the name, so the app must not see it, and this is the
            // only place that says so out loud.  Measured 2026-12-22.
            "service.adb.tcp.port",
            // The property conditions of the anti-cheat's own BRAND rules:
            // the records whose checks decide whether a brand fires, and so
            // whether the verdict is a brand's name or UnknownX86.  The
            // table hides every one of them; these are the ones it did not
            // ask about, so their absence was an intention and not a
            // measurement.  The list is the rules' own
            // (docs/codm/data/ace-emulator-rules.tsv, the type_2 conditions)
            // and the host test checks that it stays complete.
            "init.svc.asus_sp",
            "init.svc.droid4x",
            "init.svc.ldinit",
            "init.svc.microvirtd",
            "init.svc.nemu-service",
            "init.svc.noxd",
            "init.svc.pkVM_x86-setup",
            "init.svc.qemu-props",
            "init.svc.ttVM_x86-setup",
            "init.svc.vbox86-setup",
            "init.svc.xcplayerd",
            "init.svc.xdroidd",
            "init.svc.xiaopiVM-setup",
            "microvirt.inited",
            "nemud.device.id",
            "nemud.vt.status",
            "persist.sys.phoenix.mid",
            "ro.hardware.gps",
            "ro.kernel.droidbox",
            "ro.phoenix.version.build",
            "ro.product.oem",
            "ro.vendor.platform",
            "ro.xdroid",
            "sys.dt.hubdetect",
    };

    /**
     * The port's OWN properties, which the port's mechanism does not hide.
     *
     * The module made them "not there" for the apps it armed; the module
     * is retired, and the identity that replaced it carries the table and
     * not these.  They are the port's own marks -- one of them names the
     * module that is gone and one of them names the port -- so they are
     * reported as marks and NOT as a half of the identity: the identity
     * does not claim them.
     */
    private static final String[] PORT_MARKS = {
            "persist.aopc.input.10124.hide_input",
            "persist.aopc.emulator.10124.hide_input",
            "persist.aopc.h.10124",
            "persist.teambr.emulator.10124.hide_input",
            "vendor.aopc.egl_driver",
            "ro.force.debuggable",
    };

    /**
     * The port's own marks that CANNOT be hidden, and are measured apart.
     *
     * A mark in PORT_MARKS is a LEAK: it must not be there, and the count
     * of the ones that are there is the panel's own leak count.  The name
     * below is the opposite: it is there ON PURPOSE, and it is a tell the
     * port cannot close.
     *
     * It is the port's own GRALLOC.  A phone's is its vendor's own (the
     * Adreno allocator on the POCO), and this name is the PC's: "minigbm"
     * is the port's own graphics mapper, and a game that reads the name
     * learns that the device it runs on is a PC with a free software stack.
     *
     * It CANNOT be hidden, because the name is not a label: it is the
     * ROUTE the graphics stack takes.  hw_get_module() tries
     * gralloc.<ro.hardware.gralloc> and then
     * mapper.<ro.hardware.gralloc>, and this port ships ONLY
     * mapper.minigbm.so -- there is no mapper.default.so to fall back on.
     * So an app that cannot see the name cannot find the mapper, and the
     * port's own Vulkan driver answers with a NULL device.
     *
     * Measured on the live port, 2026-12-18: with the name hidden, the
     * game died in three seconds -- SIGSEGV at 0x0 in libvulkan.so's
     * GetSwapchainImagesKHR, in the game's own UnityMain thread.  With
     * the name back, the same round ran the full watch and was still
     * alive at the end.
     *
     * So it is measured and REPORTED, and it is not a leak: the mapper's
     * own name is a build-time decision, not the table's.  Marked, not
     * hidden.
     */
    private static final String[] PORT_MARKS_OPEN = {
            "ro.hardware.gralloc",
    };

    /**
     * The port's own marks, for the uids THIS INSTALLATION gave the apps.
     *
     * Each of these names carries the app's own uid -- the switch and its
     * siblings: the port's own old name, the other fork's name and the
     * port's two -- and the uid moves when the app is reinstalled.  The port's table declares them absent for every uid the
     * installation has had (measured on the port, 2026-12-18: the probe is
     * 10130 and the game is 10131), and the framework reads them in
     * system_server, which is not an armed process -- so the blindfold keeps
     * working and the APP does not see that the port has one.
     *
     * They are asked with this app's own uid, so they are the names the
     * blindfold would use for THIS app: the port's marks, measured against
     * the installation that is running.
     */
    private static final String[] PORT_MARKS_UID = {
            "persist.aopc.input.10130.hide_input",
            "persist.aopc.emulator.10130.hide_input",
            "persist.aopc.h.10130",
            "persist.teambr.emulator.10130.hide_input",
            "persist.aopc.input.10131.hide_input",
            "persist.aopc.emulator.10131.hide_input",
            "persist.aopc.h.10131",
            "persist.teambr.emulator.10131.hide_input",
    };

    /**
     * The port's own path policy, copied here.
     *
     * The image carries the paths (/system/etc/aopc/policy.paths) and the
     * daemon publishes them for every package on the app list; the app
     * can read neither of them (the file is root's and /proc/aopc/policy
     * is 0600), so the app carries its own copy -- and the copy is what
     * the measurement is checked against.  A path that is still visible to
     * this app is a path the port's policy is not hiding.
     *
     * The RUNNER is not in this list: it carries the port's own exception
     * (RUNNER_PATHS below), and it is asked on its own.  The copy of the
     * list is checked against the port's own file at build time, so it
     * cannot go stale: aopc-build-tester/build.sh compares the two.
     */
    private static final String[] POLICY_PATHS = {
            "/proc/sys/dev/mac_hid",
            "/sys/module",
            "/system/framework/oat/x86",
            "/vendor/firmware/intel",
            "/dev/__properties__",
            "/system/etc/aopc",
            "/data/aopc",
            "/sys/devices/system/cpu/online",
            "/sys/devices/system/cpu/cpu8",
            "/sys/devices/system/cpu/cpu9",
            "/sys/devices/system/cpu/cpu10",
            "/sys/devices/system/cpu/cpu11",
            "/sys/devices/system/cpu/cpu12",
            "/sys/devices/system/cpu/cpu13",
            "/sys/devices/system/cpu/cpu14",
            "/sys/devices/system/cpu/cpu15",
            "/sys/devices/system/cpu/cpufreq/policy8",
            "/sys/devices/system/cpu/cpufreq/policy9",
            "/sys/devices/system/cpu/cpufreq/policy10",
            "/sys/devices/system/cpu/cpufreq/policy11",
            "/sys/devices/system/cpu/cpufreq/policy12",
            "/sys/devices/system/cpu/cpufreq/policy13",
            "/sys/devices/system/cpu/cpufreq/policy14",
            "/sys/devices/system/cpu/cpufreq/policy15",
            "/sys/bus/virtio",
            "/proc/sys/dev/i915",
            "/sys/devices/virtual/dmi",
            "/sys/firmware/efi",
            "/system/framework/x86",
            "/system/framework/x86_64",
            "/proc/sys/fs/binfmt_misc",
            "/system/xbin/su",
            "/vendor/etc/fstab.aopc",
            "/vendor/bin/aopc_audio_setup",
            "/vendor/bin/aopc_control",
            "/vendor/bin/aopc_gpu_pm.sh",
            "/vendor/bin/aopc_ksu_check.sh",
            "/vendor/bin/aopc_select_egl.sh",
            "/system/bin/kcmdlinemodprobe",
            "/system/lib64/libclang_rt.asan-x86_64-android.so",
            "/system/lib64/libclang_rt.ubsan_standalone-x86_64-android.so",
            "/system/lib64/libclcore_x86.bc",
            "/vendor/lib64/hw/vulkan.amd.so",
            "/vendor/lib64/hw/vulkan.intel.so",
            "/vendor/lib64/hw/vulkan.nouveau.so",
            "/vendor/lib64/libdrm_amdgpu.so",
            "/system/lib/libclang_rt.asan-i686-android.so",
            "/system/lib/libclang_rt.ubsan_standalone-i686-android.so",
            "/system/lib/libclcore_x86.bc",
            "/system/bin/tinycap",
            "/system/bin/tinyhostless",
            "/system/bin/tinymix",
            "/system/bin/tinypcminfo",
            "/system/bin/tinyplay",
            "/dev/input",
            "/proc/bus/input/devices",
            "/sys/class/input",
            "/sys/kernel/debug",
            "/sys/kernel/tracing",
            "/data/adb",
            "/data/data/me.weishu.kernelsu",
            "/data/user/0/me.weishu.kernelsu",
            "/data/user_de/0/me.weishu.kernelsu",
            "/sys/bus/usb",
            "/sys/bus/hid",
            "/sys/devices/virtual/input",
            "/sys/class/leds",
            "/sys/devices/platform/i8042",
            "/dev/hidraw0",
            "/dev/hidraw1",
            "/data/local/tmp",
            "/proc/partitions",
            "/sys/block",
    };

    /**
     * The runner: the port's own exception, and the only path the policy
     * leaves visible to this app.
     *
     * The port RENAMES the translator's runner to aopchd64 (a phone has no
     * such binary), and the policy hides BOTH names from every package on
     * the app list -- the old one because the anti-cheat's own rule set
     * names it (the rule YYX-CloudInstanPlay, id 45), the new one because
     * it is the port's own mark.  The one exception is this app: it runs
     * the runner to read the translator's version, and that is the one
     * thing the policy denies it.
     *
     * So the runner is visible HERE on purpose and it is not a leak.  It
     * is a leak if a GAME can see it, and the games' view is measured
     * from the host, where every package on the app list is asked with
     * its own uid: tools/check-app-list-view.sh.  Measured on the port,
     * 2026-12-12: every package on the app list is blind to the runner
     * (stat and open both absent) and only this app sees it.
     *
     * The runner's LIBRARY is the third name here, and it carries the same
     * exception.  The port's policy hid the library from the games on
     * 2026-12-15: the library is loaded by the ZYGOTE and the app inherits
     * the mapping (the same address and the same inode in the zygote, in
     * system_server and in the app), so the app's own uid never opens it --
     * but the HOST's helper processes, the shell and ls and grep the
     * anti-cheat spawns, read the host's directory, and a walk of
     * /system/lib64 found the name there.  This app keeps the file,
     * because the runner LINKS it: without it the runner cannot start and
     * the translator's version cannot be read.
     *
     * The BRIDGE (libnb.so) is the fourth name, and it is the same case:
     * the runner links it too, and the port's policy hid it from the games
     * on the same day for the same reason -- the app inherits the mapping
     * from the zygote and never opens the file, while the anti-cheat's
     * helper processes read the host's directory.  The guest does not run
     * the runner: the measured rounds show the guest exec'ing HOST
     * binaries only (stat, head, ls, grep, printf, getprop), so the arm64
     * binary format never comes up and the bridge's own loader never runs
     * for a game.
     */
    private static final String[] RUNNER_PATHS = {
            "/system/bin/aopchd64",
            "/system/lib64/libhoudini.so",
            "/system/lib64/libnb.so",
    };

    /**
     * The properties whose value the AREA and the TABLE disagree on.
     *
     * The port's hook answers the get() path from the table, so the table's
     * value is what the app is told.  The descriptor path is the translator's
     * own: it walks the property AREA, which is the port's own.  These are
     * the names where the two answers are visibly different, so the same
     * process can be asked both ways.
     */
    /**
     * The property contexts the decisive names live in.
     *
     * They are named here because the master file -- the one that holds
     * every context's name -- is itself one of the paths the policy hides,
     * so a measurement of the hidden area cannot read the names out of it.
     */
    private static final String[] AREA_CONTEXTS = {
            "u:object_r:build_prop:s0",
            "u:object_r:default_prop:s0",
            "u:object_r:fingerprint_prop:s0",
            "u:object_r:userdebug_or_eng_prop:s0",
            "u:object_r:system_prop:s0",
            "u:object_r:bootloader_prop:s0",
    };

    private static final String[] AREA_NAMES = {
            "ro.product.cpu.abilist",
            "ro.product.cpu.abilist64",
            "ro.debuggable",
            "ro.build.type",
            "ro.build.flavor",
            "ro.build.description",
            "ro.hardware",
            "ro.product.device",
            "ro.build.version.sdk",
            "ro.build.uuid",
            "persist.sys.chromeos_channel",
            "ro.build.fingerprint",
            "ro.product.model",
            "ro.build.version.release",
    };

    /** What the app found, and what it says about it. */
    /* The report is read on a screen in a dark room: a dark ground and a
     * light text, so it does not glare. */
    /* The two plugin UUIDs the framework knows: the Widevine one and the
     * AOSP ClearKey one.
     *
     * The ClearKey UUID is the one AOSP's own factory serves:
     * frameworks/av/drm/mediadrm/plugins/clearkey/common/ClearKeyUUID.cpp
     * holds kClearKeyUUID {0xE2,0x71,0x9D,0x58,0xA9,0x85,0xB3,0xC9,
     * 0x78,0x1A,0xB0,0x30,0xAF,0x78,0xD3,0x0E} and kCommonPsshBoxUUID
     * {0x10,0x77,0xEF,0xEC,...}.  The UUID this file used to ask for
     * (ec3b7c6d-32c4-4802-8a0b-e0b15ab9c0c0) is in no AOSP source at all,
     * so no factory could ever answer it: the framework logs "No supported
     * hal instance found" and MediaDrm answers NO_INIT. */
    private static final java.util.UUID WIDEVINE_UUID =
            new java.util.UUID(0xEDEF8BA979D64ACEL, 0xA3C827DCD51D21EDL);
    private static final java.util.UUID CLEARKEY_UUID =
            new java.util.UUID(0xE2719D58A985B3C9L, 0x781AB030AF78D30EL);

    private static final int DARK_BACKGROUND = 0xFF0E1116;
    private static final int CARD = 0xFF171B22;
    private static final int DARK_TEXT = 0xFFE6E9EF;
    private static final int DARK_DIM = 0xFF98A2B3;
    private static final int DARK_OK = 0xFF5CE68C;
    private static final int DARK_BAD = 0xFFFF6B6B;

    private String javaLevel = "";
    private String gpuLevel = "";
    private String houdiniVersion = "";
    private String houdiniProps = "";
    private String cpuinfoSummary = "";
    /** The port's own files that leaked, and the listings that leaked. */
    private int fileLeaks = 0;
    private int dirLeaks = 0;
    private int unameLeaks = 0;
    private int blockerLeaks = 0;
    /** The port's own properties that are still there. */
    private int portPropLeaks = 0;
    private String drmInfo = "";
    private String drmReport = "";
    private String drmSessionLine = "";
    private boolean drmSessionOk = false;

    /**
     * The report's lines: a label and its value, in the order they were
     * measured.
     *
     * One place holds them, so the log and the screen cannot drift apart.
     */
    private final LinkedHashMap<String, String> lines = new LinkedHashMap<>();

    /** How long the app waits for the DRM plugin before it gives up on it. */
    private static final long DRM_WAIT_MS = 4000;

    /**
     * The header: what the app is, in one line.
     *
     * The desktop's caption shows the window title, so this is the first
     * thing on the screen and the last thing it can hide.  It describes
     * what the app measures -- the identity an app sees, the Houdini
     * translator that runs it, and the DRM (Widevine, ClearKey) including
     * whether a session opens -- and it carries no values: the findings
     * are the panels below.
     */
    private static final String HEADER =
            "AOPC Build Tester - what an app sees on this port: the identity,"
            + " the Houdini translator, and the DRM (Widevine, ClearKey)"
            + " sessions";

    /** The DRM plugin's answers, filled in by the worker thread. */
    private volatile String drmWorkerInfo = "";
    private volatile String drmWidevine = "";
    private volatile String drmClearkey = "";
    private volatile String drmSessionWidevine = "not measured";
    private volatile String drmSessionClearkey = "not measured";

    /**
     * Why the Widevine plugin refuses a session, in the app's own words.
     *
     * The CDM is L3 (software) and it has no device keybox: Google issues
     * that per device, and on a phone it lives in the secure element,
     * which a PC does not have.  The CDM's own error says the same thing
     * (ERROR_DRM_NOT_PROVISIONED); this says what it means here.
     *
     * The phone this port was measured against refuses the same way, with
     * the same error, so this refusal is what an L3 CDM without a keybox
     * says -- it is not a fault of this port's DRM stack.
     */
    private static final String WIDEVINE_WHY =
            "  (not provisioned: the CDM is L3 and has no device keybox --"
            + " Google's, per device, and there is no secure element here;"
            + " the phone measured against refuses the same way --"
            + " ../../../../../../../../codm/README.md)";

    /**
     * One fact, in the report and in the log.
     *
     * The label is what a script greps for, and the value is the answer.
     * Both the screen and the log are built from this one call, so they
     * cannot drift apart.
     */
    private void note(String label, String value) {
        lines.put(label, value);
        Log.i(TAG, label + ": " + value);
    }

    /**
     * The driver's three answers, one line each.
     *
     * The native side answers in three lines -- the Vulkan device, the
     * platform loader's EGL and the driver's GL -- and they are three
     * different answers, so they are three lines here as well.
     */
    private void noteGpu() {
        for (String line : gpuLevel.split("\n")) {
            String value = line.trim();
            if (value.startsWith("vulkan:")) {
                note("gpu", strip(value, "vulkan:"));
                continue;
            }
            // The card's own ids and the check of the reported ones
            // against them: the answer to "are these the hardware's ids
            // or a table's?" is a fact about the machine, not about the
            // driver, so it is read from the kernel.
            if (value.startsWith("card:")) {
                note("card", strip(value, "card:"));
                continue;
            }
            if (value.startsWith("gpu ids:")) {
                note("gpu ids", strip(value, "gpu ids:"));
                continue;
            }
            // The EGL and the GL answers sometimes arrive on ONE line.
            int at = value.indexOf(" gl: ");
            if (at > 0) {
                note("egl", strip(value.substring(0, at), "egl:"));
                note("gl", strip(value.substring(at + 5), "gl:"));
                continue;
            }
            if (value.startsWith("egl:")) {
                note("egl", strip(value, "egl:"));
            } else if (value.startsWith("gl:")) {
                note("gl", strip(value, "gl:"));
            }
        }
    }

    /** A value without its label. */
    private static String strip(String value, String prefix) {
        return value.startsWith(prefix)
                ? value.substring(prefix.length()).trim()
                : value.trim();
    }

    /** The one field the write routes are measured on. */
    private static String abiOnly() {
        return "CPU_ABI=" + Build.CPU_ABI;
    }

    /** The named fields out of a snapshot, in the order they are asked for. */
    private static String pick(String snapshot, String... keys) {
        if (snapshot == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String key : keys) {
            String value = field(snapshot, key);
            if (value == null) {
                continue;
            }
            if (out.length() > 0) {
                out.append("  ");
            }
            out.append(key).append('=').append(value);
        }
        return out.toString();
    }

    /** One "key=value" out of a snapshot. */
    private static String field(String snapshot, String key) {
        int at = snapshot.indexOf(key + "=");
        if (at < 0) {
            return null;
        }
        int from = at + key.length() + 1;
        int end = snapshot.indexOf(' ', from);
        return end < 0 ? snapshot.substring(from) : snapshot.substring(from, end);
    }

    /**
     * The touches this app receives, in the log.
     *
     * <p>The probe is the port's own instrument, and this is the one measurement it
     * could not make before: what the key mapper's engine actually injects into a game.
     * The engine sends a press, a slide and a lift, and a line per event says where the
     * touch was -- so the movement control can be measured on the device instead of only
     * in the engine's own tests.
     *
     * <p>The label is the one a script greps for: `touch:`. The event is logged in
     * `dispatchTouchEvent` and not in `onTouchEvent`, because the probe has a view of its
     * own and a view that consumes the touch would keep the activity from being asked.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        StringBuilder out = new StringBuilder();
        out.append("touch: action=").append(event.getActionMasked())
                .append(" pointers=").append(event.getPointerCount());
        for (int i = 0; i < event.getPointerCount(); i++) {
            out.append(" p").append(i).append("=")
                    .append(Math.round(event.getX(i))).append(",")
                    .append(Math.round(event.getY(i)));
        }
        Log.i(TAG, out.toString());
        return super.dispatchTouchEvent(event);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        try {
            System.loadLibrary("aopcprobe");
        } catch (Throwable t) {
            Log.i(TAG, "loadLibrary failed: " + t);
        }

        // The report runs on its own thread.  The DRM question is waited for
        // with a bound of four seconds and the session question has a bound of
        // its own, so the main thread would be held for up to eight seconds
        // inside onCreate -- and the framework kills an app that takes that
        // long ("AOPC Build Tester isn't responding"), taking the whole
        // instrument with it.  The screen is built at the end, on the main
        // thread, because a view may only be touched there.
        Thread worker = new Thread(this::measure, "aopc-probe");
        worker.start();
    }

    /**
     * The report: every measurement, off the main thread.
     */
    private void measure() {
        // The DRM plugin is asked on its own thread, and its answer is
        // waited for further down: the framework's wait for the DRM HAL
        // service can be endless -- a HAL that is declared in the VINTF
        // manifest but has no service behind it never arrives -- and a probe
        // must not be wedged by it.
        Thread drmThread = new Thread(this::readDrm, "aopc-drm");
        drmThread.start();

        javaLevel = snapshot();
        note("before", javaLevel);
        note("jni before", nativeReadBuild());

        // The GPU's own answer: the Vulkan identity the driver gives this
        // application, and the two GL identities -- the platform loader's and
        // the driver's.  Measured in this process, with this app's name.
        gpuLevel = nativeGpuIdentity();
        noteGpu();

        // The translator that is running this app: its own version, and
        // the bridge it was loaded through.
        houdiniVersion = readTranslatorVersion();
        houdiniProps = nativeTranslator();
        note("houdini", houdiniVersion + "  " + houdiniProps.replace("\n", "  "));

        // The DRM plugin this app can reach: the Widevine one when the
        // port has it, the AOSP ClearKey one when it does not.
        try {
            drmThread.join(DRM_WAIT_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (drmThread.isAlive()) {
            drmInfo = "no DRM answer in " + DRM_WAIT_MS
                    + " ms (the DRM HAL is declared but not serving)";
            drmReport = drmInfo;
            drmSessionLine = "no session was asked";
        } else {
            drmInfo = drmWorkerInfo;

            // The sessions are a second question, and they get a second
            // bound: a plugin that answers its own name and then hangs on
            // openSession() must not take the identity down with it.
            Thread sessionThread = new Thread(this::readDrmSessions,
                    "aopc-drm-session");
            sessionThread.start();
            try {
                sessionThread.join(DRM_WAIT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            String widevineSession = drmSessionWidevine;
            boolean timedOut = sessionThread.isAlive();
            if (timedOut) {
                widevineSession = "timed out after " + DRM_WAIT_MS
                        + " ms (the CDM did not answer)";
            }
            // The DRM stack's verdict is "a session opened", not "the
            // Widevine one opened": the port's ClearKey factory opens a
            // real session, and the Widevine plugin's refusal is a state
            // (no device keybox), not a failure of the port's DRM.  The
            // refusal still carries the CDM's own error, and the reason is
            // spelled out so the line can be read on its own.
            boolean widevineOpened = drmSessionWidevine.equals("opened");
            boolean clearkeyOpened = drmSessionClearkey.equals("opened");
            drmSessionOk = !timedOut && (widevineOpened || clearkeyOpened);
            if (widevineOpened) {
                drmSessionLine = "session Widevine: opened";
            } else if (clearkeyOpened) {
                drmSessionLine =
                        "session ClearKey: opened (Widevine not provisioned)";
            } else {
                drmSessionLine = "session: " + widevineSession;
            }
            drmReport = "Widevine: " + drmWidevine
                    + "\nClearKey: " + drmClearkey
                    + "\nsession Widevine: " + widevineSession
                    + (widevineOpened ? "" : WIDEVINE_WHY)
                    + "\nsession ClearKey: " + drmSessionClearkey;
        }
        note("drm", drmReport);

        // The cpuinfo the app sees for itself: the guest is served an
        // arm64 one, and these are its model, its processor count and its
        // features.  The file itself is a page of the same lines.
        cpuinfoSummary = readCpuinfoModel();
        note("cpuinfo", cpuinfoSummary);

        // The SAME file, read through the GUEST's own syscalls.  The host's
        // reading above is the port's real file (the Intel model name); the
        // guest's is the translator's answer, and the translator builds it
        // from the host's own topology -- so the guest's processor count is
        // the port's core count, and the two readings differ.
        note("guest cpuinfo", guestCpuinfoSummary());

        // The count the app's own JAVA sees.  A translated app's Java runs
        // in the host's runtime, so this is the port's own core count --
        // and it is the number the anti-cheat's report prints as
        // "processorCount", which the identity's eight do not match.
        note("processors", processorsSummary());

        // The maps, read from each side: the host through libc, the guest
        // through the translator's dispatcher.  The two are compared here,
        // because the difference between them is the measurement.
        String hostMaps = readMaps();
        String guestMaps = nativeReadMaps();
        saveMaps("maps-host.txt", hostMaps);
        saveMaps("maps-guest.txt", guestMaps);
        note("maps", compareMaps(hostMaps, guestMaps));

        // The same file, read by ANOTHER process: the anti-cheat's read.
        String foreign = readMapsForeign();
        note("maps: a foreign reader", compareReads(hostMaps, foreign) + " helper: " + foreignHelper);

        // The anti-cheat's own three checks, from the guest: which one
        // of them sets the flag that calls the process x86.  The package
        // name goes with them: the anti-cheat drops every path that holds
        // its own package's name, and the probe is its own package.
        note("ace scans", nativeAceScan(getPackageName(), hostMaps));

        // The port's own files, from both sides: the host through libc's
        // open, the guest through the translator's dispatcher.  A file
        // that carries the port's own answers is a leak, and the report
        // says which side leaked it.
        note("port files", portFilesReport());

        // The kernel's own name, read the way a game reads it: uname(2).
        // The port's release string and the port's machine are what say
        // "this is not a phone", and they are not in any file.
        note("port name", unameNameReport());

        // The listings, from both sides: the host through libc's readdir,
        // the guest through the translator's getdents64.
        note("port dirs", portDirsReport());

        // The input devices, from the games' view: the port's own touch
        // screen is a virtual device, and a device the games can open is
        // a device they can name.
        note("input devices", inputReport());

        // The app's own device LIST: the framework's half of the blindfold.
        note("device list", deviceListReport());

        // The blocker: the paths the port's own config denies to the app,
        // on both sides of the bridge, and the one call a path rule cannot
        // close.
        note("blocker", blockerReport());
        note("blocker exec", blockerExecReport());
        note("the interpreter path the games can read", interpreterPathReport());

        // The four routes a Java field can be written through.  Each one
        // writes the ABI and reads it back, and the value it read back is
        // the whole answer: the long snapshots that used to follow each of
        // them repeated the same four fields over and over.
        note("native JNI", nativeWriteBuild(PHONE_ABI) + " -> " + abiOnly());

        // put it back, so the Java routes are measured on their own
        note("restore", nativeWriteBuild("x86_64") + " -> " + abiOnly());

        note("reflective", tryReflective());
        note("unsafe", tryUnsafe());
        note("varhandle", tryVarHandle());

        note("final", snapshot());

        // The table's answers: the identity's property half.
        PropsReport props = readProps();
        note("props", props.summary());
        if (props.detail.length() > 0) {
            note("props that did not answer", props.detail.toString().trim());
        }

        // The settings half: the keys the framework answers to an app.
        // The port's adb is the port's own door, and a phone with no
        // debugging on answers 0 for the key that says so.
        note("settings", readSettings());

        // The class and the table: the zygote fills the class, and the two
        // must not say different things about the same fact.
        note("build vs the table", buildVsTableReport());

        // The enumeration: every property there is, and what it says.
        EnumReport enumeration = readEnumeration();
        note("enumeration", enumeration.summary());
        if (!enumeration.detail.isEmpty()) {
            note("enumerated properties that carry the port's marks", enumeration.detail);
        }

        // The port's own path policy: every path on the port's list, asked
        // from both sides of the bridge.
        PolicyReport policy = readPolicy();
        note("policy", policy.summary());
        if (!policy.detail.isEmpty()) {
            note("policy that is still visible", policy.detail);
        }
        note("the runner", policy.runnerSummary());
        if (!policy.runnerDetail.isEmpty()) {
            note("the runner as this app sees it", policy.runnerDetail);
        }

        // The port's own properties: the marks the identity does not carry.
        note("port properties", portPropertiesReport());

        // The AREA, read through the descriptor: the path the port's hook
        // does not cover.  The get() answer is above; this is the other one.
        String area;
        try {
            area = nativePropsArea(AREA_NAMES);
        } catch (Throwable t) {
            area = "THREW: " + t;
        }
        note("area", area == null ? "(null)" : area.trim());

        // The RAW route: the area mapped by the GUEST itself, with no
        // property API in between.  The descriptor above is the port's
        // hook; this is the file surface, and it is the port's own lever
        // (the kernel's path policy) that answers it.
        String guestArea;
        try {
            guestArea = guestAreaReport();
        } catch (Throwable t) {
            guestArea = "THREW: " + t;
        }
        note("guest area", guestArea == null ? "(null)" : guestArea.trim());

        // The area's mappings, by address: what the path policy does not
        // reach, because a mapping inherited from the zygote is not a path.
        String guestAreaMem;
        try {
            guestAreaMem = nativeGuestAreaMem(AREA_NAMES);
        } catch (Throwable t) {
            guestAreaMem = "THREW: " + t;
        }
        note("guest area mem", guestAreaMem == null ? "(null)" : guestAreaMem.trim());

        // The area's own counts, and the identity's own line.
        AreaFacts areaFacts = readAreaFacts(guestAreaMem == null ? "" : guestAreaMem,
                guestArea == null ? "" : guestArea);
        note("area facts", areaFacts.summary());
        note("identity", identitySummary(props, areaFacts, policy));
        // The ANDROID_ID the framework answers for THIS app.  It is the id
        // the game hashes into the DeviceId it reports, so it is the one
        // number the server can recognise a device by.
        note("android id", String.valueOf(
                Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID)));

        // The screen is built on the main thread: a view may only be
        // touched there, and the report is the answer.
        runOnUiThread(() -> show(props, enumeration, areaFacts, policy));
    }

    /**
     * The property AREA, mapped by the guest itself.
     *
     * The area's files are named after the property CONTEXTS, and the
     * master file (/dev/__properties__/property_info) holds the names as
     * plain strings.  The directory itself is 0711 -- searchable, not
     * readable -- so the names come from the master and not from a
     * listing: the guest cannot list that directory, and neither can the
     * app.
     *
     * The names asked for are the same ones the descriptor path is asked
     * for, so the two answers can be read name by name.
     */
    /**
     * The settings an app is answered, and what it is told.
     *
     * Settings.Global.ADB_ENABLED is the key that says whether the device
     * has adb debugging on, and any app can read it.  The port's own patch
     * answers 0 to an app, because a phone with no debugging on answers 0,
     * while the port's own side -- root, the system, the shell -- keeps the
     * truth: the framework's own services own the state machine behind the
     * key, and they start adbd and stop it.
     */
    private String readSettings() {
        String name = Settings.Global.ADB_ENABLED;
        String value;
        try {
            value = Settings.Global.getString(getContentResolver(), name);
        } catch (RuntimeException e) {
            value = "(" + e.getClass().getSimpleName() + ")";
        }

        // The same key, asked for the way a caller asks for it when it does
        // not want the framework's own cache: the provider's own call.  The
        // public API redacts the value for a third-party app -- the key
        // carries that promise in the framework's own source -- and this is
        // the path that does not go through the redaction.
        String direct;
        try {
            Bundle b = getContentResolver().call(Settings.Global.CONTENT_URI,
                    "GET_global", name, null);
            direct = b == null ? "(null)"
                    : String.valueOf(b.getString("value"));
        } catch (RuntimeException e) {
            direct = "(" + e.getClass().getSimpleName() + ")";
        }
        return name + "=" + value + " direct=" + direct;
    }

    private String guestAreaReport() {
        java.util.List<String> paths = new java.util.ArrayList<>();
        paths.add("/dev/__properties__/property_info");
        try (FileInputStream in = new FileInputStream("/dev/__properties__/property_info")) {
            String text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            int at = 0;
            while (true) {
                int start = text.indexOf("u:object_r:", at);
                if (start < 0) break;
                int end = text.indexOf('\0', start);
                if (end < 0) break;
                paths.add("/dev/__properties__/" + text.substring(start, end));
                at = end + 1;
            }
        } catch (Throwable t) {
            // The master file is one of the paths the policy hides, so when
            // the area is hidden the names cannot be read from it.  The
            // well-known contexts are then the paths to ask for: the
            // measurement is the GUEST's open, and it has to run even when
            // the guest cannot see the directory.
            for (String name : AREA_CONTEXTS) {
                paths.add("/dev/__properties__/" + name);
            }
        }
        return nativeGuestPropArea(paths.toArray(new String[0]), AREA_NAMES);
    }

    // --- the report -------------------------------------------------------

    /**
     * What the properties answered, and how many of them are the phone's.
     *
     * "Accepted" is the app's own word for it: the property came back with
     * the value the port's identity says it has.  "Rejected" is a property
     * that came back with something else -- the port's own value, or
     * nothing at all.
     */
    private static class PropsReport {
        int asked;
        int accepted;
        int rejected;
        int absentAsked;
        int absentOk;
        int absentBad;
        String note = "";
        StringBuilder detail = new StringBuilder();

        String summary() {
            if (asked == 0) {
                return "no property could be asked for (" + note + ")";
            }
            String out = accepted + " accepted, " + rejected + " rejected, of " + asked + " asked";
            if (absentAsked > 0) {
                out += "; " + absentOk + " of " + absentAsked + " absent properties are absent";
                if (absentBad > 0) {
                    out += " (" + absentBad + " are PRESENT)";
                }
            }
            return out;
        }
    }

    /**
     * The properties, asked through the call the module hooks.
     */
    private PropsReport readProps() {
        PropsReport out = new PropsReport();
        String[] names = new String[IDENTITY.length];
        for (int i = 0; i < IDENTITY.length; i++) {
            names[i] = IDENTITY[i][0];
        }

        String raw = nativeProps(names);
        if (raw == null || raw.startsWith("no __system_property_get")) {
            out.note = raw == null ? "nothing" : raw;
            return out;
        }

        java.util.Map<String, String> answered = new java.util.HashMap<>();
        for (String line : raw.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                answered.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }

        for (String[] pair : IDENTITY) {
            out.asked++;
            String value = answered.get(pair[0]);
            if (value == null) {
                out.rejected++;
                out.detail.append(pair[0]).append("=<?>\n");
            } else if (value.equals(pair[1])) {
                out.accepted++;
            } else {
                out.rejected++;
                out.detail.append(pair[0]).append('=').append(value).append('\n');
            }
        }

        // The properties that must NOT be there: the check is a find(),
        // because a get() cannot tell an absent property from an empty one.
        String absentRaw = nativePropsAbsent(ABSENT_MARKS);
        for (String line : absentRaw.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String name = line.substring(0, eq);
            String state = line.substring(eq + 1);
            out.absentAsked++;
            if ("absent".equals(state)) {
                out.absentOk++;
            } else {
                out.absentBad++;
                out.detail.append(name).append(" is PRESENT (it must not be)\n");
            }
        }
        return out;
    }

    /**
     * The class against the table: the fields the zygote filled and the
     * table answers for, one by one.
     *
     * The property side is read through the same call the identity's own
     * check uses, so the two sides are the same layer: a field that
     * disagrees with the table is the ZYGOTE's value showing through, and
     * the zygote's value is the host's.
     */
    private String buildVsTableReport() {
        buildMismatches = 0;
        String[] names = new String[BUILD_VS_TABLE.length];
        for (int i = 0; i < BUILD_VS_TABLE.length; i++) {
            names[i] = BUILD_VS_TABLE[i][1];
        }
        String raw = nativeProps(names);
        if (raw == null || raw.startsWith("no __system_property_get")) {
            return "(the property API is not in this process)";
        }
        java.util.Map<String, String> answered = new java.util.HashMap<>();
        for (String line : raw.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                answered.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        StringBuilder detail = new StringBuilder();
        int asked = 0;
        for (String[] pair : BUILD_VS_TABLE) {
            String property = answered.get(pair[1]);
            if (property == null) {
                continue;   // the table says nothing about this one
            }
            asked++;
            String expected = property;
            if ("millis".equals(pair[3])) {
                try {
                    expected = String.valueOf(Long.parseLong(property) * 1000L);
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            if (!expected.equals(pair[2])) {
                buildMismatches++;
                detail.append(pair[0]).append(" is ").append(pair[2])
                        .append(", the table says ").append(expected).append('\n');
            }
        }
        if (asked == 0) {
            return "the table answers none of the class's fields";
        }
        return buildMismatches + " of " + asked + " Build field(s) disagree with the table"
                + (buildMismatches > 0 ? "\n" + detail : "");
    }

    /**
     * The area, as this process holds it.
     *
     * The path policy answers the path: the guest's own open of the area's
     * files fails, and the guest maps no area of its own.  A mapping the
     * app INHERITED from the zygote is not a path, so the policy does not
     * reach it -- and the bytes are in this process's own address space,
     * where the guest can read them.  The count is how many of the port's
     * own real values the area holds, which is what a detector's own scan
     * of its memory finds.
     */
    private static class AreaFacts {
        int inherited;
        int values;
        int files;
        int opened;
        int mapped;

        String summary() {
            if (inherited == 0) {
                return "the area is not in this process's memory";
            }
            return "the area IS in this process's memory, and it holds "
                    + values + " of the port's own values";
        }

        /**
         * The area's FILE route, which is a different route from the memory.
         *
         * The path policy answers the FILES: the app cannot open them, and
         * the count is how many of them it could open anyway.  The MAPPING
         * the app inherited from the zygote is not a path at all, and it is
         * the other count (the inherited one).
         */
        String fileSummary() {
            return opened + " of " + files + " of the area's files are open to this app";
        }
    }

    /**
     * The port's own path policy, and what it does for this app.
     *
     * Every path on the port's list is asked twice: once by the app's own
     * libc and once by the guest, through the translator.  A path that is
     * still there on either side is a path the policy is not hiding, and a
     * game would see it.
     */
    private static class PolicyReport {
        int total;
        int hidden;
        String detail = "";
        String runnerDetail = "";

        String summary() {
            if (total == 0) {
                return "the port's policy carries no paths";
            }
            return hidden + " of " + total + " of the port's own paths are hidden";
        }

        String runnerSummary() {
            return "the port's own exception: the policy hides it from"
                    + " every package on the app list but this one, which runs it to"
                    + " read the translator's version.  The games' view is measured from"
                    + " the host, where each package is asked with its own uid:"
                    + " tools/check-app-list-view.sh";
        }
    }

    /**
     * The ARMED view of the port's own paths.
     *
     * The instrument asks a shell under a game's package name, and it used
     * to be the GAMES' view: the policy matched on the NAME a process
     * answers to (the first string of its command line), so a process that
     * answered to a game's name got that game's rules.
     *
     * It is not the games' view any more.  The policy arms a process by its
     * UID first, and a process the uid names has its command line not read
     * at all (patches/linux/0022: a packer renames itself, and the uid is
     * the one thing it cannot).  The shell below runs with the INSTRUMENT's
     * uid, that uid is armed (the tester is on the app list), and the rules
     * that apply are the INSTRUMENT's own.  Measured on the port,
     * 2026-12-12: the same shell sees the runner with the instrument's uid
     * and does not see it with the game's uid.
     *
     * So what is measured here is the ARMED view: what the port hides from
     * an armed app.  The GAMES' view is measured from the host, where each
     * package is asked with its own uid: tools/check-app-list-view.sh.
     *
     * The exception stays honest: the instrument may read the translator's
     * runner (that is how it learns the translator's version) and the games
     * may not, so the runner's own path is a leak only if the GAMES can see
     * it.
     */
    private static final String MEASURED_PKG = "com.activision.callofduty.shooter";

    /**
     * Is this path the translator's runner?
     *
     * The port holds the runner for this app (RUNNER_PATHS), so the app
     * sees it and the games must not: it is the port's own exception and
     * not a leak.
     */
    private static boolean isRunner(String path) {
        for (String runner : RUNNER_PATHS) {
            if (runner.equals(path)) {
                return true;
            }
        }
        return false;
    }

    /** Is the path there, as an armed process sees it? */
    private static boolean armedPathThere(String path) {
        String out = nativeGameShell(MEASURED_PKG,
                "if [ -e \"" + path + "\" ]; then echo yes; else echo no; fi");
        return out.trim().equals("yes");
    }

    /** The names an armed process sees in a directory. */
    private static java.util.List<String> armedListDir(String dir) {
        java.util.List<String> names = new java.util.ArrayList<>();
        String prefix = dir.endsWith("/") ? dir : dir + "/";
        for (String line : nativeGameShell(MEASURED_PKG,
                "for f in " + prefix + "*; do echo \"$f\"; done").split("\n")) {
            String name = line.trim();
            if (name.isEmpty()) continue;
            if (name.startsWith(prefix)) name = name.substring(prefix.length());
            names.add(name);
        }
        return names;
    }

    /**
     * The port's own path policy, asked as an ARMED process.
     *
     * The answer has to be "not there": that is the view the policy is for.
     * The runner is not in the list -- it carries the port's own exception
     * (RUNNER_PATHS), so it is asked on its own and it is not a leak.
     */
    private PolicyReport readPolicy() {
        PolicyReport out = new PolicyReport();
        StringBuilder detail = new StringBuilder();
        for (String path : POLICY_PATHS) {
            out.total++;

            boolean armedThere = armedPathThere(path);
            boolean hostThere = new File(path).exists();

            if (!armedThere) {
                out.hidden++;
            } else {
                detail.append(path).append(" host=").append(hostThere ? "there" : "absent");
                detail.append(" armed=").append(armedThere ? "there" : "absent");
                detail.append(" LEAK\n");
            }
        }
        out.detail = detail.toString().trim();

        /* The runner: the port's own exception.  It is visible here on
         * purpose, and it is a leak only if a GAME can see it. */
        StringBuilder runner = new StringBuilder();
        for (String path : RUNNER_PATHS) {
            boolean armedThere = armedPathThere(path);
            boolean hostThere = new File(path).exists();
            runner.append(path).append(" host=").append(hostThere ? "there" : "absent");
            runner.append(" armed=").append(armedThere ? "there" : "absent");
            runner.append(" -- the port's own exception\n");
        }
        out.runnerDetail = runner.toString().trim();
        return out;
    }

    /**
     * A count in a piece of text: "properties: 412" or "values=9".
     *
     * The native side writes its counts in a machine-readable line, so the
     * Java reads the numbers out of it and not out of the prose around it.
     */
    private static int count(String text, String key) {
        int at = text.indexOf(key);
        while (at >= 0) {
            int i = at + key.length();
            while (i < text.length() && (text.charAt(i) == '=' || text.charAt(i) == ':'
                    || text.charAt(i) == ' ')) {
                i++;
            }
            int n = 0;
            boolean any = false;
            while (i < text.length() && Character.isDigit(text.charAt(i))) {
                n = n * 10 + (text.charAt(i) - '0');
                i++;
                any = true;
            }
            if (any) return n;
            at = text.indexOf(key, at + 1);
        }
        return -1;
    }

    /**
     * The area's own counts, out of the native reports.
     *
     * The memory report says what the app INHERITED from the zygote, and
     * the file report says what it can OPEN: two routes, two answers.
     */
    private AreaFacts readAreaFacts(String report, String fileReport) {
        AreaFacts out = new AreaFacts();
        out.inherited = count(report, "inherited");
        out.values = count(report, "values");
        out.files = count(fileReport, "files");
        out.opened = count(fileReport, "opened");
        out.mapped = count(fileReport, "mapped");
        if (out.inherited < 0) out.inherited = 0;
        if (out.values < 0) out.values = 0;
        if (out.files < 0) out.files = 0;
        if (out.opened < 0) out.opened = 0;
        if (out.mapped < 0) out.mapped = 0;
        return out;
    }

    /**
     * The ENUMERATION: every property there is, and what it says.
     *
     * The named reads are answered from the table, but the enumeration is
     * not one of them: __system_property_foreach walks the area, and the
     * area holds the port's own values and the port's own names.  So the
     * count of the properties that carry the port's marks is a half of the
     * identity in its own right.
     */
    private static class EnumReport {
        int properties;
        int tells;
        int accepted;
        String detail = "";

        String summary() {
            if (properties == 0) {
                return "the enumeration is not available";
            }
            String out = tells + " of " + properties
                    + " enumerated properties say something about the port";
            if (accepted > 0) {
                out += " (" + accepted + " of them the port's own GL knobs,"
                        + " carried on purpose: they are read inside the app)";
            }
            return out;
        }
    }

    /** The enumeration, and the properties that carry the port's marks. */
    private EnumReport readEnumeration() {
        EnumReport out = new EnumReport();
        String raw = nativePropsEnum();
        if (raw == null || raw.startsWith("no __system_property_foreach")) {
            out.detail = raw == null ? "(nothing)" : raw;
            return out;
        }
        out.properties = count(raw, "properties");
        out.tells = count(raw, "tells");
        out.accepted = count(raw, "accepted");
        if (out.properties < 0) out.properties = 0;
        if (out.tells < 0) out.tells = 0;
        if (out.accepted < 0) out.accepted = 0;
        out.detail = raw.trim();
        return out;
    }

    /**
     * The port's own properties, and which of them are there.
     *
     * These are not the identity's: the identity carries the table, and
     * these are the port's own marks that the table does not answer.  A
     * game reads every property there is, so they are measured and their
     * count goes into the panel.
     */
    private String portPropertiesReport() {
        Marks own = askMarks(PORT_MARKS, "PRESENT (it must not be)");
        portPropLeaks = own.present;
        String summary = own.present + " of " + PORT_MARKS.length + " are present\n" + own.detail;

        /*
         * The uid-scoped marks, asked with this app's own uid.
         *
         * They are a separate list because they are a different thing: the
         * marks above are the port's own marks for good and all, and these
         * are the blindfold's own names for the uids THIS INSTALLATION
         * has.  A name that is declared absent for a uid the installation
         * no longer has costs nothing, and a name that is NOT declared
         * absent for a uid it HAS is a switch the game could read.
         */
        Marks uid = askMarks(PORT_MARKS_UID, "PRESENT (it must not be)");
        portPropLeaks += uid.present;
        String tail = "the blindfold's own names for this installation: "
                + uid.present + " of " + PORT_MARKS_UID.length + " are present\n"
                + uid.detail;

        /*
         * The marks that CANNOT be hidden, measured apart.
         *
         * They are here on purpose, so "present" is the CORRECT answer for
         * them and it is not a leak: the panel counts the leaks, and a
         * mark that cannot be closed must not be counted as one.  What the
         * line says is that the tell is still there and why.
         */
        Marks open = askMarks(PORT_MARKS_OPEN, "present (it cannot be hidden)");
        return summary + tail + "the port's own marks that cannot be hidden: "
                + open.present + " of " + PORT_MARKS_OPEN.length + " are present\n"
                + open.detail;
    }

    /**
     * One list of the port's own marks, asked and counted.
     *
     * The three lists are the same question with three answers, so they are
     * asked the same way: one native call, one line per name, and the names
     * that are THERE are the ones the panel counts.  The word after a
     * present name is the only thing that differs between them -- a mark
     * that must not be there and a mark that cannot be hidden are not the
     * same line.
     */
    private Marks askMarks(String[] names, String presentWord) {
        Marks m = new Marks();
        for (String line : nativePropsAbsent(names).split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String name = line.substring(0, eq);
            String state = line.substring(eq + 1);
            if ("absent".equals(state)) {
                m.detail.append(name).append(" absent\n");
            } else {
                m.present++;
                m.detail.append(name).append(" ").append(presentWord).append("\n");
            }
        }
        return m;
    }

    /** How many of a list of marks are there, and what each one answered. */
    private static class Marks {
        int present;
        final StringBuilder detail = new StringBuilder();
    }

    /**
     * The verdict: is the identity working, and if not, what is missing.
     *
     * Five things have to hold at once, and each of them is a fact the app
     * measured itself: the Java level is the tablet's (the ABI, the
     * machine, the device), the table answers every property it carries,
     * the properties the table says must not be there are not there, the
     * property AREA's FILES are not open to this app, and the port's own
     * paths are hidden from this app on both sides of the bridge.
     *
     * The port's own marks -- the files, the listings, the properties that
     * carry the port's name, and the property AREA's MAPPING, which the app
     * inherits from the zygote and never opens -- are NOT part of it: the
     * identity does not claim them, and they are reported on their own, in
     * their own line of the panel and their own section of the report.  The
     * area's mapping is the port's own open item: it is not a path, so the
     * path policy cannot reach it (docs/codm/91-, docs/codm/92-).
     */
    private String verdict(PropsReport props, EnumReport enumeration,
                         AreaFacts area, PolicyReport policy) {
        boolean abi = PHONE_ABI.equals(Build.CPU_ABI);
        boolean arch = "aarch64".equals(System.getProperty("os.arch"));
        boolean device = PHONE_DEVICE.equals(Build.MODEL)
                && Build.FINGERPRINT.contains(PHONE_PRODUCT)
                && Build.FINGERPRINT.contains(PHONE_CODENAME);
        boolean gpu = gpuLevel.contains(PHONE_GPU);
        boolean properties = props.asked > 0 && props.rejected == 0;
        boolean absent = props.absentAsked == 0 || props.absentBad == 0;
        boolean enumerationClean = enumeration.tells == 0;
        boolean areaFilesClosed = area.opened == 0;
        boolean policyHidden = policy.total > 0 && policy.hidden == policy.total;

        StringBuilder why = new StringBuilder();
        if (!abi) why.append(" Build.CPU_ABI is ").append(Build.CPU_ABI).append(", not ").append(PHONE_ABI).append(';');
        if (!arch) why.append(" os.arch is ").append(System.getProperty("os.arch")).append(", not aarch64;");
        if (!device) why.append(" Build.MODEL is ").append(Build.MODEL).append(", not a ").append(PHONE_DEVICE)
                .append("; the fingerprint is ").append(Build.FINGERPRINT).append(';');
        if (!gpu) why.append(" the GPU does not answer with ").append(PHONE_GPU).append(';');
        if (!properties) {
            why.append(' ').append(props.asked).append(" properties were asked for, ")
                    .append(props.rejected).append(" did not answer with the phone's value;");
        }
        if (!absent) {
            why.append(' ').append(props.absentBad).append(" properties that must not be there ARE there;");
        }
        if (!enumerationClean) {
            why.append(' ').append(enumeration.tells).append(" of the enumerated properties say something about the port;");
        }
        if (!areaFilesClosed) {
            why.append(' ').append(area.opened).append(" of the area's files are still open to this app;");
        }
        if (!policyHidden) {
            why.append(' ').append(policy.total - policy.hidden).append(" of the port's own paths are still visible;");
        }
        if (buildMismatches > 0) {
            why.append(' ').append(buildMismatches)
                    .append(" Build field(s) disagree with the identity table (the zygote's value is showing through);");
        }

        if (why.length() == 0) {
            return "THE IDENTITY IS WORKING";
        }
        return "THE IDENTITY IS NOT WORKING:" + why;
    }

    /**
     * The identity's own line: how the identity reaches this process.
     *
     * The identity is in the tree: the zygote reads the app list at every
     * fork and arms the packages on it, and the table answers the property
     * reads of an armed process.  The module that used to do this is
     * retired, so there is no module log to read and no module count to
     * show -- the app's own measurements are the answer.
     */
    private String identitySummary(PropsReport props, AreaFacts area,
                                   PolicyReport policy) {
        return "in the tree: the zygote arms the packages on the app list and the"
                + " table answers the reads of an armed process (the module is"
                + " retired).  properties " + props.accepted + "/" + props.asked
                + ", area " + area.fileSummary()
                + ", policy " + policy.hidden + "/" + policy.total + " paths hidden"
                + " (the runner is the port's own exception)";
    }

    /**
     * The port's own marks, in one line.
     *
     * They are not the identity's, and the identity does not claim them --
     * but they are what a game can still read, so the panel says how many
     * of them there are.
     */
    private String marksSummary(AreaFacts area) {
        int areaValues = area == null ? 0 : area.values;
        int total = portPropLeaks + fileLeaks + dirLeaks + blockerLeaks
                + areaValues + unameLeaks;
        if (total == 0) {
            return "the port's own marks: none visible";
        }
        return "the port's own marks: " + total + " still visible (" + portPropLeaks
                + " propert" + (portPropLeaks == 1 ? "y," : "ies,") + fileLeaks
                + " file(s), " + dirLeaks + " listing(s), " + blockerLeaks
                + " blocked path(s), " + areaValues
                + " value(s) in this process's memory: the area's mapping,"
                + " inherited from the zygote, not opened by this app), "
                + unameLeaks + " uname answer(s)";
    }

    /**
     * The report on the screen.
     *
     * The app has no resources at all, so the view is built in code: a
     * scrollable text and a button.  The button asks the Vulkan 1.0 question
     * in a process of its own, because that question is the one that can take
     * the process down (page 61), and a report that dies with it is no
     * report.
     */
    private void show(PropsReport props, EnumReport enumeration, AreaFacts area,
                      PolicyReport policy) {
        String verdictText = verdict(props, enumeration, area, policy);
        boolean working = verdictText.startsWith("THE IDENTITY IS WORKING");
        // The verdict is a line of the report and a line of the log: it is
        // the answer the app exists for, and a script has to be able to
        // read it without a screen.
        note("verdict", verdictText);

        // The two answers the app exists for -- is the spoof working, and
        // how many of the properties were accepted -- sit in a fixed panel.
        // The report scrolls; the answers do not scroll out of sight.
        LinearLayout verdictCard = panel();

        TextView verdictView = new TextView(this);
        verdictView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        verdictView.setTextSize(22);
        verdictView.setLetterSpacing(0.02f);
        verdictView.setText(verdictText);
        verdictView.setTextColor(working ? DARK_OK : DARK_BAD);
        verdictCard.addView(verdictView);

        TextView propsView = new TextView(this);
        propsView.setTypeface(Typeface.DEFAULT);
        propsView.setTextSize(15);
        propsView.setText(props.summary());
        propsView.setTextColor(DARK_DIM);
        verdictCard.addView(propsView);

        // What the verdict is made of, in one line: the table's answers,
        // the area and the policy.  A red verdict can then be read.
        TextView halvesView = new TextView(this);
        halvesView.setTypeface(Typeface.DEFAULT);
        halvesView.setTextSize(13);
        halvesView.setText(props.accepted + "/" + props.asked + " properties, "
                + enumeration.summary() + ", " + area.summary() + ", "
                + policy.summary());
        halvesView.setTextColor(DARK_DIM);
        verdictCard.addView(halvesView);

        // The port's own marks: not the identity's, and reported anyway.
        TextView marksView = new TextView(this);
        marksView.setTypeface(Typeface.DEFAULT);
        marksView.setTextSize(13);
        marksView.setText(marksSummary(area));
        marksView.setTextColor(DARK_DIM);
        verdictCard.addView(marksView);

        // The runtime's own answers, in their own panel: the translator,
        // the DRM plugin and the cpuinfo the guest is served -- three groups,
        // each with its own label, green when the answer is there and red
        // when it is not.
        boolean drmFound = drmInfo.contains("vendor=");
        boolean houdiniFound = !houdiniVersion.isEmpty()
                && !houdiniVersion.startsWith("(");
        LinearLayout runtimeCard = panel();

        runtimeCard.addView(groupLabel("TRANSLATOR"));

        TextView versionView = new TextView(this);
        versionView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        versionView.setTextSize(20);
        versionView.setText(houdiniFound ? houdiniVersion
                : "version not found: " + houdiniVersion);
        versionView.setTextColor(houdiniFound ? DARK_OK : DARK_BAD);
        runtimeCard.addView(versionView);

        TextView bridgeView = new TextView(this);
        bridgeView.setTypeface(Typeface.DEFAULT);
        bridgeView.setTextSize(13);
        bridgeView.setText(houdiniProps.replace("\n", "  "));
        bridgeView.setTextColor(DARK_DIM);
        runtimeCard.addView(bridgeView);

        runtimeCard.addView(groupLabel("DRM"));

        TextView drmView = new TextView(this);
        drmView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        drmView.setTextSize(17);
        drmView.setText(drmInfo);
        drmView.setTextColor(drmFound ? DARK_OK : DARK_BAD);
        runtimeCard.addView(drmView);

        TextView drmSessionView = new TextView(this);
        drmSessionView.setTypeface(Typeface.DEFAULT);
        drmSessionView.setTextSize(13);
        drmSessionView.setText(drmSessionLine);
        drmSessionView.setTextColor(drmSessionOk ? DARK_DIM : DARK_BAD);
        runtimeCard.addView(drmSessionView);

        runtimeCard.addView(groupLabel("CPU"));

        TextView cpuView = new TextView(this);
        cpuView.setTypeface(Typeface.DEFAULT);
        cpuView.setTextSize(14);
        cpuView.setText(cpuinfoSummary);
        cpuView.setTextColor(DARK_TEXT);
        runtimeCard.addView(cpuView);

        // The report itself is data, so it stays monospaced, and it is a
        // document: three sections, one fact per line, the label in the dim
        // colour and the value in the text colour.
        TextView text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(14);
        text.setTextIsSelectable(true);
        text.setPadding((int) (18 * density()), (int) (14 * density()),
                (int) (18 * density()), (int) (18 * density()));
        text.setBackground(card());
        text.setText(document());
        text.setTextColor(DARK_TEXT);

        Button button = darkButton("ask the Vulkan 1.0 question (its own process)");
        button.setOnClickListener(v -> startActivity(
                new android.content.Intent(this, Vulkan10Activity.class)));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.TOP);
        root.setBackgroundColor(DARK_BACKGROUND);

        int margin = (int) (12 * density());
        // The desktop draws its caption over the top of the app's window, so
        // the first panel starts below the caption's strip: the answers are
        // in the window title too, which the caption shows, but a panel the
        // caption covers is a panel nobody reads.
        LinearLayout.LayoutParams verdictParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        verdictParams.setMargins(margin, (int) (64 * density()) + margin,
                margin, margin);

        LinearLayout.LayoutParams runtimeParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        runtimeParams.setMargins(margin, 0, margin, margin);

        root.addView(verdictCard, verdictParams);
        root.addView(runtimeCard, runtimeParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setPadding(margin, 0, margin, margin);
        scroll.addView(text);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(button, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(root);

        // The desktop's caption shows the window title, so the header is
        // on the caption as well: it cannot scroll away and it does not
        // hide under the caption.  It says what the app is for, not what
        // it found -- the findings are the panels below, and the caption
        // is too small to be a second copy of them.
        setTitle(HEADER);
    }

    /** A rounded panel for the answers at the top of the report. */
    private LinearLayout panel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(card());
        panel.setPadding((int) (18 * density()), (int) (16 * density()),
                (int) (18 * density()), (int) (16 * density()));
        return panel;
    }

    /** The panel's own background: a card on the dark ground. */
    private GradientDrawable card() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(CARD);
        drawable.setCornerRadius(18 * density());
        drawable.setStroke(Math.max(1, (int) density()), 0x1FFFFFFF);
        return drawable;
    }

    /**
     * The report as a document.
     *
     * Three sections, one fact per line, the label in the dim colour and
     * the value in the text colour.  The values come out of the same
     * measurements the log carries, so the two cannot drift apart.
     */
    private CharSequence document() {
        SpannableStringBuilder out = new SpannableStringBuilder();

        section(out, "MEASUREMENTS");
        entry(out, "java", pick(lines.get("before"), "CPU_ABI", "os.arch",
                "MODEL", "HARDWARE", "TYPE", "SDK_INT"));
        entry(out, "jni", pick(lines.get("jni before"), "CPU_ABI",
                "HARDWARE", "TYPE", "SDK_INT"));
        entry(out, "gpu", lines.get("gpu"));
        entry(out, "card", lines.get("card"));
        entry(out, "gpu ids", lines.get("gpu ids"));
        entry(out, "egl", lines.get("egl"));
        entry(out, "gl", lines.get("gl"));
        entry(out, "houdini", lines.get("houdini"));
        String drm = lines.get("drm");
        if (drm != null) {
            for (String line : drm.split("\n")) {
                entry(out, "", line);
            }
        }
        entry(out, "cpuinfo", lines.get("cpuinfo"));
        entry(out, "maps", lines.get("maps"));

        section(out, "THE IDENTITY");
        entry(out, "verdict", lines.get("verdict"));
        entry(out, "identity", lines.get("identity"));
        entry(out, "props", lines.get("props"));
        entry(out, "props that did not answer", lines.get("props that did not answer"));
        entry(out, "enumeration", lines.get("enumeration"));
        entry(out, "enumerated properties that carry the port's marks",
                lines.get("enumerated properties that carry the port's marks"));
        entry(out, "area facts", lines.get("area facts"));
        entry(out, "area", lines.get("area"));
        entry(out, "guest area", lines.get("guest area"));
        entry(out, "guest area mem", lines.get("guest area mem"));
        entry(out, "policy", lines.get("policy"));
        entry(out, "policy that is still visible", lines.get("policy that is still visible"));
        entry(out, "the runner", lines.get("the runner"));
        entry(out, "the runner as this app sees it", lines.get("the runner as this app sees it"));

        section(out, "THE PORT'S OWN MARKS");
        entry(out, "port properties", lines.get("port properties"));
        String files = lines.get("port files");
        if (files != null) {
            for (String line : files.split("\n")) {
                entry(out, "", line);
            }
        }
        String dirs = lines.get("port dirs");
        if (dirs != null) {
            for (String line : dirs.split("\n")) {
                entry(out, "", line);
            }
        }
        String name = lines.get("port name");
        if (name != null) {
            for (String line : name.split("\n")) {
                entry(out, "", line);
            }
        }
        String blocker = lines.get("blocker");
        if (blocker != null) {
            for (String line : blocker.split("\n")) {
                entry(out, "", line);
            }
        }
        entry(out, "blocker exec", lines.get("blocker exec"));
        entry(out, "the interpreter path the games can read",
                lines.get("the interpreter path the games can read"));

        section(out, "WRITE ROUTES");
        entry(out, "native JNI", lines.get("native JNI"));
        entry(out, "reflective", lines.get("reflective"));
        entry(out, "unsafe", lines.get("unsafe"));
        entry(out, "varhandle", lines.get("varhandle"));
        entry(out, "restore", lines.get("restore"));
        entry(out, "final", pick(lines.get("final"), "CPU_ABI", "os.arch",
                "MODEL", "HARDWARE"));
        return out;
    }

    /** A section label: small, dim and spaced out. */
    private void section(SpannableStringBuilder out, String title) {
        if (out.length() > 0) {
            out.append('\n');
        }
        int start = out.length();
        out.append(title).append("\n\n");
        out.setSpan(new ForegroundColorSpan(DARK_DIM), start,
                start + title.length(), 0);
        out.setSpan(new StyleSpan(Typeface.BOLD), start,
                start + title.length(), 0);
    }

    /** One line: the label in the dim colour, the value in the text colour. */
    private void entry(SpannableStringBuilder out, String label, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        int start = out.length();
        out.append(pad(label)).append(value).append('\n');
        out.setSpan(new ForegroundColorSpan(DARK_DIM), start,
                start + label.length(), 0);
    }

    /** The label column, padded so the values line up. */
    private static String pad(String label) {
        StringBuilder out = new StringBuilder(label);
        while (out.length() < 13) {
            out.append(' ');
        }
        return out.toString();
    }

    /** A group label inside a panel: small, dim and spaced out. */
    private TextView groupLabel(String title) {
        TextView label = new TextView(this);
        label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        label.setTextSize(11);
        label.setLetterSpacing(0.18f);
        label.setText(title);
        label.setTextColor(DARK_DIM);
        label.setPadding(0, (int) (12 * density()), 0, (int) (4 * density()));
        return label;
    }

    /** The button, in the app's own colours instead of the platform's. */
    private Button darkButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(DARK_TEXT);
        button.setTextSize(14);
        button.setBackground(card());
        button.setPadding((int) (18 * density()), (int) (16 * density()),
                (int) (18 * density()), (int) (16 * density()));
        return button;
    }

    /** The display's density, so the panels are the same size everywhere. */
    private float density() {
        return getResources().getDisplayMetrics().density;
    }

    /**
     * The DRM plugin this app can reach.
     *
     * MediaDrm asks the framework's DRM service for a plugin by UUID: the
     * Widevine one first, because that is what a phone has, and the AOSP
     * ClearKey one second, because that is what the port has when Widevine
     * is not installed.  Each plugin answers with its own vendor, its version
     * and its description: the three a DRM client asks for before it plays
     * anything.  The security level is asked as well: it is the question
     * that says whether the CDM can protect anything (L1 is the
     * hardware-backed level, L3 the software one), and a plugin that
     * refuses the question has no answer to give -- the ClearKey one
     * refuses it, the Widevine one answers.
     *
     * The panel shows the plugin that answered: Widevine's when it is there,
     * ClearKey's when it is not.  The report carries both, so the fallback is
     * measured even when it is not the one on screen.
     */
    private void readDrm() {
        drmWidevine = drmOf(WIDEVINE_UUID);
        drmClearkey = drmOf(CLEARKEY_UUID);
        if (!drmWidevine.startsWith("no plugin")) {
            drmWorkerInfo = "Widevine: " + drmWidevine;
        } else if (!drmClearkey.startsWith("no plugin")) {
            drmWorkerInfo = "ClearKey: " + drmClearkey + "   (no Widevine plugin)";
        } else {
            drmWorkerInfo = "no DRM plugin (Widevine and ClearKey both refused)";
        }
    }

    /** One plugin's own answers, or why it did not answer. */
    private static String drmOf(java.util.UUID uuid) {
        MediaDrm drm = null;
        try {
            drm = new MediaDrm(uuid);
            String vendor = drm.getPropertyString(MediaDrm.PROPERTY_VENDOR);
            String version = drm.getPropertyString(MediaDrm.PROPERTY_VERSION);
            String description = drm.getPropertyString(MediaDrm.PROPERTY_DESCRIPTION);
            String level = securityLevel(drm);
            return "vendor=" + vendor + " version=" + version
                    + " level=" + level + " (" + description + ")";
        } catch (Throwable t) {
            return "no plugin (" + reason(t) + ")";
        } finally {
            if (drm != null) {
                try {
                    drm.close();
                } catch (Throwable ignored) {
                    // the answer is already in hand
                }
            }
        }
    }

    /**
     * The plugin's own security level: L1, L3 or SW.
     *
     * The level is what says whether the CDM's protection is backed by
     * the hardware (L1) or by the software (L3).  A plugin that refuses
     * the question has no level to report, and that refusal is the answer.
     */
    private static String securityLevel(MediaDrm drm) {
        try {
            // The name is written out because the constant for it is
            // hidden in the framework: the property is the CDM's own
            // "securityLevel", and it is what the plugin answers.
            String level = drm.getPropertyString("securityLevel");
            return (level == null || level.isEmpty()) ? "(empty)" : level;
        } catch (Throwable t) {
            return "(the plugin refuses the question)";
        }
    }

    /**
     * Whether the plugin's own session can be opened.
     *
     * The plugin's properties say that it is there; a session says that it
     * works.  A CDM that answers its own name and cannot open a session is
     * a name and nothing else, and a game that asks for DRM wants the
     * second one.
     */
    private static String sessionOf(java.util.UUID uuid) {
        MediaDrm drm = null;
        try {
            drm = new MediaDrm(uuid);
            // A client property may be set here -- the plugin passes it
            // to the CDM, which answers "App set unknown string property
            // X" for the names it does not know (the Widevine repo's
            // probe tries a list of them).  Nothing here depends on one,
            // so none is set: the session answer below is the verdict.
            byte[] session = drm.openSession();
            drm.closeSession(session);
            return "opened";
        } catch (Throwable t) {
            return "refused (" + reason(t) + ")";
        } finally {
            if (drm != null) {
                try {
                    drm.close();
                } catch (Throwable ignored) {
                    // the answer is already in hand
                }
            }
        }
    }

    /**
     * The sessions of both plugins, each on its own.
     *
     * The session is asked after the identity, and in the other order: the
     * ClearKey one fails at once when there is no factory, so its answer is
     * in hand before the Widevine one is asked -- and the Widevine one is
     * the one that can hang for ever.
     */
    private void readDrmSessions() {
        drmSessionClearkey = sessionOf(CLEARKEY_UUID);
        drmSessionWidevine = sessionOf(WIDEVINE_UUID);
    }

    /** What an exception says, in one line. */
    private static String reason(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isEmpty()) {
            message = t.getClass().getSimpleName();
        }
        // The framework's message carries its own log lines with it: the
        // first line is the one that says what happened, and the rest is
        // the log of the service that said it.
        message = message.split("\n")[0].trim();
        if (message.length() > 90) {
            message = message.substring(0, 90) + "...";
        }
        return message;
    }

    /** The values a game reads. */
    private static String snapshot() {
        return snapshotAbi()
                + " os.arch=" + System.getProperty("os.arch")
                + " uname.machine=" + unameMachine()
                + " os.name=" + System.getProperty("os.name")
                + " os.version=" + System.getProperty("os.version")
                + " uname.sysname=" + unameSysname()
                + " uname.release=" + unameRelease()
                + " TYPE=" + Build.TYPE
                + " SDK_INT=" + Build.VERSION.SDK_INT
                + " FINGERPRINT=" + Build.FINGERPRINT
                + " HARDWARE=" + Build.HARDWARE
                + " MODEL=" + Build.MODEL
                // The four fields the identity table drives and the class does
                // not answer on its own: the zygote writes them into the
                // child at the fork, and a build that leaves them alone
                // hands the app the zygote's own values.
                + " HOST=" + Build.HOST
                + " TIME=" + Build.TIME
                + " RADIO=" + Build.RADIO
                + " PREVIEW_SDK_INT=" + Build.VERSION.PREVIEW_SDK_INT
                + " cpuinfo=" + readCpuinfoModel()
                + " uname_m=" + childUnameMachine()
                + " bridge=" + bridgeInThisProcess();
    }

    private static String snapshotAbi() {
        return "CPU_ABI=" + Build.CPU_ABI
                + " CPU_ABI2=" + Build.CPU_ABI2
                + " SUPPORTED_ABIS=" + Arrays.toString(Build.SUPPORTED_ABIS)
                + " SUPPORTED_64_BIT_ABIS=" + Arrays.toString(Build.SUPPORTED_64_BIT_ABIS);
    }

    /** The host's uname, read natively -- what the x86_64 libc says. */
    private static String unameMachine() {
        try {
            return Os.uname().machine;
        } catch (Throwable t) {
            return "unavailable(" + t + ")";
        }
    }

    /**
     * The native uname's own name -- what the libc says the system is called.
     *
     * This is the native side of the JVM's os.name: the VM fills that
     * property from uname() when it starts, and the module's uname hook is
     * installed in this process, so the two can be compared.
     */
    private static String unameSysname() {
        try {
            return Os.uname().sysname;
        } catch (Throwable t) {
            return "unavailable(" + t + ")";
        }
    }

    /**
     * The native uname's own release -- what the libc says the kernel is.
     *
     * This is the native side of the JVM's os.version, which the VM fills
     * from the same call.
     */
    private static String unameRelease() {
        try {
            return Os.uname().release;
        } catch (Throwable t) {
            return "unavailable(" + t + ")";
        }
    }

    /**
     * A summary of the cpuinfo the app sees for itself.
     *
     * The app is an arm64 guest, so this read does not reach the kernel's own
     * file: the translator serves the guest a cpuinfo of its own, and the
     * module's path policy serves that one a file of its own.  The arm64
     * cpuinfo has no "model name" line -- it has "CPU implementer",
     * "CPU architecture" and "Features" -- so the summary asks for the
     * lines it actually has.
     */
    private static String readCpuinfoModel() {
        String text = readCpuinfoText();
        if (text.isEmpty()) {
            return "(failed)";
        }
        int processors = 0;
        String features = "";
        String model = "";
        String hardware = "";
        String part = "";
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("processor")) {
                processors++;
            } else if (trimmed.startsWith("Features")) {
                features = valueOf(trimmed);
            } else if (model.isEmpty() && (trimmed.startsWith("model name")
                    || trimmed.startsWith("Model"))) {
                model = valueOf(trimmed);
            } else if (hardware.isEmpty() && trimmed.startsWith("Hardware")) {
                hardware = valueOf(trimmed);
            } else if (part.isEmpty() && trimmed.startsWith("CPU part")) {
                part = valueOf(trimmed);
            }
        }
        StringBuilder out = new StringBuilder();
        out.append(processors).append(" cpus");
        String name = !model.isEmpty() ? model : (!hardware.isEmpty() ? hardware : part);
        if (!name.isEmpty()) out.append(" model=").append(name);
        if (!features.isEmpty()) out.append(" features=").append(features);
        return out.toString();
    }

    /** The value after the colon of a cpuinfo line. */
    private static String valueOf(String line) {
        int colon = line.indexOf(':');
        return colon < 0 ? "" : line.substring(colon + 1).trim();
    }

    /**
     * The whole cpuinfo the app sees for itself, as the guest reads it.
     *
     * This is the file a game would read, in the form the game would read
     * it: the arm64 one, with the arm64 features and the arm64 implementer.
     */
    private static String readCpuinfoText() {
        try (FileInputStream in = new FileInputStream("/proc/cpuinfo")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * The cpuinfo the GUEST sees, read through the guest's own syscalls.
     *
     * The translator intercepts the guest's open of /proc/cpuinfo and serves
     * a file it builds from the host's topology: the number of processor
     * blocks is the number of the host's ONLINE cpus, and every block is a
     * copy of the first one.  So this is the count a game reads -- and the
     * count it reads is the port's own core count, not the eight the
     * identity claims.
     *
     * The summary says the count, the identity lines and whether the
     * Intel model name is in it: those are the three things that differ
     * from the host's own file.
     */
    private String guestCpuinfoSummary() {
        String text = nativeGuestCpuinfo();
        if (text.isEmpty() || text.startsWith("openat ")) {
            return text.isEmpty() ? "(empty)" : text;
        }
        int processors = 0;
        String features = "";
        String hardware = "";
        String implementer = "";
        String model = "";
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("processor")) {
                processors++;
            } else if (trimmed.startsWith("Features")) {
                features = valueOf(trimmed);
            } else if (hardware.isEmpty() && trimmed.startsWith("Hardware")) {
                hardware = valueOf(trimmed);
            } else if (implementer.isEmpty() && trimmed.startsWith("CPU implementer")) {
                implementer = valueOf(trimmed);
            } else if (model.isEmpty() && trimmed.startsWith("model name")) {
                model = valueOf(trimmed);
            }
        }
        StringBuilder out = new StringBuilder();
        out.append(processors).append(" cpus");
        if (!hardware.isEmpty()) out.append(" hardware=").append(hardware);
        if (!implementer.isEmpty()) out.append(" implementer=").append(implementer);
        if (!features.isEmpty()) out.append(" features=").append(features);
        if (!model.isEmpty()) out.append(" model=").append(model);
        else out.append(" model=(none)");
        return out.toString();
    }

    /**
     * The processor count, as the app's own Java sees it.
     *
     * Runtime.availableProcessors() is the libcore route: a sysconf of
     * _SC_NPROCESSORS_CONF, which bionic answers from
     * /sys/devices/system/cpu/possible -- the port's own core count.
     * The guest's cpuinfo says eight (the identity's tablet), so the two
     * answers are the port's and the phone's, and they disagree.
     */
    private String processorsSummary() {
        int available = Runtime.getRuntime().availableProcessors();
        String online = "";
        try {
            for (String line : new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("/sys/devices/system/cpu/online"))).split("\n")) {
                if (!line.trim().isEmpty()) online = line.trim();
            }
        } catch (Throwable t) {
            online = "(cannot read it: " + t + ")";
        }
        return available + " from Runtime.availableProcessors(); /sys/devices/system/cpu/online says " + online;
    }

    /**
     * What a CHILD process says when it is asked for the machine.
     *
     * The hook that rewrites uname() lives in this process, and a child is a
     * different process: exec replaces its address space, so whatever this
     * process answers, the child answers on its own.  This is the answer a
     * game gets when it shells out.
     *
     * Returns the trimmed first line of the child's stdout, or "(failed)"
     * when the process cannot be started or exits non-zero.
     */
    private static String childUnameMachine() {
        try {
            Process child = Runtime.getRuntime().exec(new String[]{"uname", "-m"});
            String out = null;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                out = in.readLine();
            }
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getErrorStream()))) {
                in.readLine();
            }
            int code = child.waitFor();
            if (code != 0 || out == null || out.trim().isEmpty()) {
                return "(failed)";
            }
            return out.trim();
        } catch (Throwable t) {
            return "(failed)";
        }
    }

    /**
     * Is the native bridge in THIS process?
     *
     * libnb.so is the shim ART loads, and libhoudini.so is the translator it
     * loads in turn.  If they are in the maps, ART initialised the bridge
     * here; if they are not, os.arch is uname()'s answer and nothing else.
     */
    private static String bridgeInThisProcess() {
        StringBuilder found = new StringBuilder();
        int lines = 0;
        try (BufferedReader in = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = in.readLine()) != null) {
                lines++;
                if (line.contains("libnb.so") || line.contains("libhoudini.so")
                        || line.contains("libnativebridge_lazy.so")) {
                    String name = line.substring(line.indexOf('/'));
                    if (found.indexOf(name) < 0) {
                        if (found.length() > 0) found.append(',');
                        found.append(name);
                    }
                }
            }
        } catch (Throwable t) {
            return "unavailable(" + t + ")";
        }
        if (found.length() == 0) {
            /* Not there yet: the bridge is initialised by the first native
             * call, and this snapshot is taken before any.  The final
             * snapshot of the report says so in as many words. */
            return "not yet (the first native call initialises it)";
        }
        return found.toString();
    }

    /**
     * The names that mean the x86 layer: the translator, the native bridge and
     * the x86_64 runtime.
     *
     * The first 40 lines of a maps file are the anonymous mappings and the ART
     * cache: they name no library at all, and the measurement that matters --
     * the translator, the native bridge and the x86_64 runtime -- is far below
     * them.  So the whole file is read and the two readings are compared.
     */
    private static final String[] X86_NAMES = {"x86_64", "houdini", "libnb"};

    /**
     * The process's own maps, as the HOST sees them.
     *
     * This is the x86_64 side of the reading: the app process itself, read
     * through libc.  The native half reads the same path from the GUEST,
     * and the two are not the same file -- the module's host filter and the
     * module's guest filter answer them separately, so the difference
     * between the two readings is the measurement.
     *
     * The WHOLE file, not the first 40 lines: the first 40 name no library at
     * all, and the x86 layer is far below them.
     */
    private static String readMaps() {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new FileReader("/proc/self/maps"))) {
                String line;
                while ((line = in.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "unavailable(" + t + ")\n";
        }
    }

    /**
     * A reading, kept in a file instead of in logcat.
     *
     * A maps file is a quarter of a megabyte and the probe reads it twice, so
     * logging both readings puts half a megabyte into logcat on every run --
     * noise for something the comparison below already reduces to the lines
     * that differ.  The reading is kept, in the app's own files directory, and
     * the log carries the path it can be pulled from.
     */
    private String saveMaps(String name, String text) {
        File file = new File(getFilesDir(), name);
        try (FileWriter out = new FileWriter(file)) {
            out.write(text);
        } catch (Throwable t) {
            return name + " was not saved (" + t + ")";
        }
        return file.getAbsolutePath() + " (" + mapLines(text).size() + " line(s))";
    }

    /** What the helper said: its exit code, or the error that stopped it. */
    private static String foreignHelper = "not run";

    /**
     * The lines of a reading, without the empty one.
     *
     * A reading ends with a newline, so splitting it on newlines leaves an
     * empty string at the end -- and a set that counts it says the file has one
     * line more than it has.  That empty string is not a mapping either, so it
     * is dropped: the count is the number of mappings the reading carries.
     */
    private static Set<String> mapLines(String text) {
        Set<String> lines = new LinkedHashSet<>();
        for (String line : text.split("\n")) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    /**
     * The maps, read by ANOTHER process.
     *
     * The reading above is this process's OWN: /proc/self/maps, read by the
     * process whose maps they are.  That is the GUEST's read, and it is the
     * one the translator has to keep working -- with every x86 mapping gone
     * it kills the guest.
     *
     * The anti-cheat's read is a different read: it spawns a helper (stat,
     * ls, grep) and the helper reads the game's maps.  That helper is
     * another PROCESS -- another mm, the same uid -- so the kernel can tell
     * the two reads apart, and the port's own filter answers the foreign one
     * with the phone's answer: the host's x86 libraries go with its
     * binaries.
     *
     * So this is the read the anti-cheat makes: a child of this process,
     * carrying this process's uid, reading this process's maps.
     */
    private static String readMapsForeign() {
        try {
            Process child = Runtime.getRuntime().exec(
                    new String[]{"cat", "/proc/" + android.os.Process.myPid() + "/maps"});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                String line;
                while ((line = in.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            // The helper's own words: its exit code and what it said on
            // stderr.  A helper that was refused says so there, and a
            // reading that is empty because of that refusal is a different
            // answer from a reading that is empty because the filter hid
            // everything -- so the reason is part of the measurement.
            StringBuilder err = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getErrorStream()))) {
                String line;
                while ((line = in.readLine()) != null) {
                    err.append(line).append('\n');
                }
            }
            int code = child.waitFor();
            foreignHelper = "exit=" + code + " stderr=" + err.toString().trim();
            return sb.toString();
        } catch (Throwable t) {
            foreignHelper = "threw " + t;
            return "";
        }
    }

    /**
     * The two reads of one file, side by side.
     *
     * The own read and the foreign read are the same file and two different
     * answers, and the difference is what the anti-cheat's helper sees.
     */
    private String compareReads(String own, String foreign) {
        Set<String> o = mapLines(own);
        Set<String> f = mapLines(foreign);
        Set<String> hidden = new LinkedHashSet<>(o);
        hidden.removeAll(f);

        StringBuilder diff = new StringBuilder();
        diff.append("--- the own read has these, the foreign one does not (")
                .append(hidden.size()).append(") ---\n");
        for (String line : hidden) {
            diff.append(line).append('\n');
        }
        saveMaps("maps-foreign-diff.txt", diff.toString());

        return "own lines=" + o.size()
                + " foreign lines=" + f.size()
                + " ownX86=" + countX86(o)
                + " foreignX86=" + countX86(f)
                + " hiddenFromForeign=" + hidden.size();
    }

    /**
     * The two readings, compared.
     *
     * Every mapping the host sees and the guest does not, and every mapping
     * the guest sees and the host does not -- plus the count of the lines that
     * name the x86 layer on each side, which is the number that says whether
     * the guest can see the translator at all.
     */
    /**
     * The maps comparison, in one line.
     *
     * The counts are the measurement.  The lines that differ are the
     * evidence, and there are hundreds of them -- far too many to read on
     * a screen -- so they go into a file of their own.
     */
    private String compareMaps(String host, String guest) {
        Set<String> h = mapLines(host);
        Set<String> g = mapLines(guest);
        Set<String> hostOnly = new LinkedHashSet<>(h);
        hostOnly.removeAll(g);
        Set<String> guestOnly = new LinkedHashSet<>(g);
        guestOnly.removeAll(h);

        StringBuilder diff = new StringBuilder();
        diff.append("--- only the host sees these (").append(hostOnly.size())
                .append(") ---\n");
        for (String line : hostOnly) {
            diff.append(line).append('\n');
        }
        diff.append("--- only the guest sees these (").append(guestOnly.size())
                .append(") ---\n");
        for (String line : guestOnly) {
            diff.append(line).append('\n');
        }
        saveMaps("maps-diff.txt", diff.toString());

        return "host lines=" + h.size()
                + " guest lines=" + g.size()
                + " hostOnly=" + hostOnly.size()
                + " guestOnly=" + guestOnly.size()
                + " hostX86=" + countX86(h)
                + " guestX86=" + countX86(g);
    }

    /** How many of the lines name the x86 layer: the translator or x86 code. */
    private static int countX86(Set<String> lines) {
        int n = 0;
        for (String line : lines) {
            for (String name : X86_NAMES) {
                if (line.contains(name)) {
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    // --- the routes -------------------------------------------------------

    /**
     * The reflective write.
     *
     * Android 17 refuses reflective writes to static final fields in apps
     * that target a recent API (the field is a "trusted final"), so this is
     * expected to fail -- and the failure is the measurement.
     */
    private static String tryReflective() {
        try {
            Field field = Build.class.getDeclaredField("CPU_ABI");
            field.setAccessible(true);
            field.set(null, PHONE_ABI);
            return "ok -> CPU_ABI=" + Build.CPU_ABI;
        } catch (Throwable t) {
            return t.getClass().getName() + ": " + t.getMessage();
        }
    }

    /**
     * The Unsafe write.
     *
     * sun.misc.Unsafe is a stub on Android: it delegates to
     * jdk.internal.misc.Unsafe, and the stub itself does not declare
     * staticFieldBase/staticFieldOffset.  Both are tried.
     */
    private static String tryUnsafe() {
        try {
            Class<?> stub = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = stub.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object unsafe = theUnsafe.get(null);

            Method base = findMethod(stub, "staticFieldBase", Field.class);
            Method offset = findMethod(stub, "staticFieldOffset", Field.class);
            Method put = findMethod(stub, "putObject", Object.class, long.class, Object.class);
            String where = "sun.misc.Unsafe";

            if (base == null || offset == null || put == null) {
                Field internal = stub.getDeclaredField("theInternalUnsafe");
                internal.setAccessible(true);
                Object inner = internal.get(null);
                Class<?> innerClass = inner.getClass();
                base = findMethod(innerClass, "staticFieldBase", Field.class);
                offset = findMethod(innerClass, "staticFieldOffset", Field.class);
                put = findMethod(innerClass, "putObject", Object.class, long.class, Object.class);
                unsafe = inner;
                where = "jdk.internal.misc.Unsafe";
            }
            if (base == null || offset == null || put == null) {
                return where + " has no static field helpers";
            }

            Field field = Build.class.getDeclaredField("CPU_ABI");
            Object slot = base.invoke(unsafe, field);
            long at = (Long) offset.invoke(unsafe, field);
            put.invoke(unsafe, slot, at, PHONE_ABI);
            return "ok (" + where + ") -> CPU_ABI=" + Build.CPU_ABI;
        } catch (Throwable t) {
            return t.getClass().getName() + ": " + t.getMessage();
        }
    }

    /** The VarHandle route -- the modern way to write a static field. */
    private static String tryVarHandle() {
        try {
            MethodHandles.Lookup lookup =
                    MethodHandles.privateLookupIn(Build.class, MethodHandles.lookup());
            VarHandle handle = lookup.findStaticVarHandle(Build.class, "CPU_ABI", String.class);
            handle.set(PHONE_ABI);
            return "ok -> CPU_ABI=" + Build.CPU_ABI;
        } catch (Throwable t) {
            return t.getClass().getName() + ": " + t.getMessage();
        }
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... args) {
        try {
            return owner.getDeclaredMethod(name, args);
        } catch (Throwable t) {
            return null;
        }
    }

    // --- the native half --------------------------------------------------

    /** Reads Build's fields through JNI -- the way the detector reads them. */
    private static native String nativeReadBuild();

    /**
     * The process's own maps, read from the GUEST.
     *
     * The native half runs under the translator, so its open of
     * /proc/self/maps goes through the translator's syscall dispatcher --
     * which is where the module's guest filter sits.  The Java read above
     * goes through libc, which is where the host filter sits.  Two readings
     * of one process, one from each side.
     */
    private static native String nativeReadMaps();

    /**
     * The anti-cheat's three checks, measured from inside the guest.
     *
     * The modules walk (the eligible set and what architecture each
     * module is), the properties, and the self-memory probe (a thread of
     * its own and the eight bytes below the link register it starts
     * with).  All three are read from the GUEST, so the port's own
     * filter is in the way exactly as it is for a game.
     *
     * The package's own name goes with them: the anti-cheat drops every
     * path that holds it, and the probe is its own package.  The host's
     * maps go with them too: the third scan reads its eight bytes with a
     * DIRECT load, so the port's filter does not stand between it and
     * the word, and the host's view is the one that says whether the
     * address is mapped.
     */
    private static native String nativeAceScan(String packageName, String hostMaps);

    private static native String nativeGuestCpuinfo();

    /** Writes Build's fields through JNI -- the way a native module would. */
    private static native String nativeWriteBuild(String abi);

    /**
     * The GPU's identity, read in this process: the Vulkan device name, the
     * vendor and device ids, the driver version, the driver id, the driver
     * name and the driver info, and then the two GL identities -- the
     * platform loader's eglQueryString and the driver's glGetString.
     */
    private static native String nativeGpuIdentity();
    private static native String nativeTranslator();

    /**
     * The translator's own version, asked of the translator itself.
     *
     * /system/bin/aopchd64 --version prints it ("Houdini version:
     * 17.0.0_z.39885.g").  The blob cannot be read: the port's path policy
     * denies the translator to the app, which is the right answer for a game
     * and no answer for this report -- so the app asks the tool, and the
     * tool answers.
     */
    private static String readTranslatorVersion() {
        Throwable last = null;
        // The port renames the translator's runner to aopchd64, because
        // "/system/bin/houdini64" is a path the anti-cheat's rule set knows.
        // The new name is asked first and the old one is the fallback, for
        // an image that predates the rename.
        for (String runner : new String[] {"/system/bin/aopchd64", "/system/bin/houdini64"}) {
            try {
                Process process = new ProcessBuilder(runner, "--version")
                        .redirectErrorStream(true)
                        .start();
                String out = new String(process.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8);
                process.waitFor();
                for (String line : out.split("\n")) {
                    if (line.toLowerCase().contains("version")) {
                        return line.trim();
                    }
                }
                return out.trim().isEmpty() ? "(no answer)" : out.trim();
            } catch (Throwable t) {
                last = t;
            }
        }
        return "(failed: " + last + ")";
    }

    /**
     * The same Vulkan question, asked with a Vulkan 1.0 instance.
     *
     * A 1.0 instance is not allowed to ask for a 1.1 command.  The driver
     * refuses it, and the loader answers with the 1.0 data -- that is the
     * fix, and this is the call that proves it.
     */
    static native String nativeVulkan10();

    /**
     * The properties, read through the call the module hooks.
     *
     * The names come in, and "name=value" lines come back: what the app is
     * told, one line per property.
     */
    private static native String nativeProps(String[] names);

    /**
     * The properties that must NOT EXIST.
     *
     * A property that is not there and a property that is there and is empty
     * read the same through __system_property_get -- both answer an empty
     * value -- so the difference is only visible through
     * __system_property_find, which answers NULL for a property that is not
     * in the area at all.  A device without the property has no descriptor
     * for it, and a detector that asks for the descriptor learns that it is
     * not there.
     */
    private static native String nativePropsAbsent(String[] names);

    /**
     * The properties, read through the DESCRIPTOR.
     *
     * The names come in, and "name=value [how]" lines come back: what the
     * property AREA holds, which is the port's own area and not the table.
     */
    private static native String nativePropsArea(String[] names);

    /**
     * The property AREA, mapped by the GUEST itself.
     *
     * The paths and the names come in, and the lines that come back are
     * what the guest's own mapping of the area holds.  This is the RAW
     * route: no property API is involved, so the port's hook in bionic
     * cannot see it, and the answer is the port's own value.
     */
    private static native String nativeGuestPropArea(String[] paths, String[] names);

    /**
     * The area's MAPPINGS, read by address.
     *
     * The path policy hides the area's files, and the guest's own open of
     * them fails.  The mappings are inherited from the zygote, though, so
     * the question that is left is whether the guest can read those pages.
     * This asks, with the guest's own maps and the guest's own
     * /proc/self/mem.
     */
    private static native String nativeGuestAreaMem(String[] names);

    /**
     * The property ENUMERATION: every property there is.
     *
     * The named reads are answered from the port's table, and the
     * enumeration is not one of them: it walks the area, so the names and
     * values it reports are the port's own.
     */
    private static native String nativePropsEnum();


    /**
     * The port's own files, read from the GUEST.
     *
     * The paths come in, and "path:length:content" lines come back: what
     * the guest sees of the port's own files -- the command line, the
     * kernel's own strings, the mount table.
     */
    private static native String nativeGuestFiles(String[] paths);

    /**
     * The names of a directory, as the GUEST sees them.
     *
     * The listing goes through the translator's dispatcher, which is where
     * the module's guest filter sits.
     */
    private static native String nativeGuestList(String path);

    /**
     * Is a path there, as the GUEST sees it.
     *
     * The question goes through the translator's dispatcher, where the
     * module's guest filter sits.  The answer carries the errno, because
     * "not there" and "not there, errno 13" are different answers.
     */
    private static native String nativeGuestAccess(String[] paths);

    /**
     * Can the guest RUN one of the port's own binaries?
     *
     * execve() does not go through libc's open(), so this is the one hole
     * a path rule does not close on its own.
     */
    private static native String nativeGuestExec(String path);

    /**
     * The GAMES' view: a shell that answers to a game's package name.
     *
     * The kernel's path policy matches on the name a process answers to,
     * so a shell under a game's name gets that game's rules.
     */
    private static native String nativeGameShell(String pkg, String script);

    // --- the port's own files ---------------------------------------------

    /**
     * The port's own files, and what each of them must NOT say.
     *
     * These are the files that give the port away: the command line names
     * the x86 machine, the kernel's own strings name the build host, and
     * the mount table carries the translator's own mount.  A phone has
     * none of them, so the answer the app gets must not carry them either.
     *
     * Each entry is the path, the string that must not be in it, and what
     * that string is -- so a failure says what leaked and not merely that
     * something did.
     */
    private static final String[][] PORT_FILES = {
            {"/proc/cmdline", "Virtual-1", "the x86 display adapter's mode"},
            {"/proc/cmdline", "amdgpu", "the discrete GPU's own options"},
            {"/proc/cmdline", "nouveau", "the other GPU's own options"},
            {"/proc/cmdline", "console=tty0", "the console of a PC"},
            {"/proc/cmdline", "root=/dev/ram0", "the PC's own root device"},
            {"/proc/cmdline", "BOOT_IMAGE=/bzImage", "the PC's own bootloader"},
            {"/proc/cmdline", "fstab_suffix=aopc", "the port's own settings"},
            {"/proc/cmdline", "boot_part_uuid", "the port's own settings"},
            {"/proc/cmdline", "aopc_logs", "the port's own settings"},
            {"/proc/cmdline", "permissive", "the port's own SELinux state"},
            {"/proc/version", "lenovo@fedora", "the BUILD HOST's name"},
            {"/proc/version", "7.3.11-android17", "the port's own kernel"},
            {"/proc/sys/kernel/osrelease", "7.3.11-android17",
                    "the port's own kernel"},
            {"/proc/sys/kernel/version", "lenovo@fedora",
                    "the BUILD HOST's name"},
            {"/proc/sys/kernel/version", "7.3.11-android17",
                    "the port's own kernel"},
            {"/proc/sys/kernel/arch", "x86_64",
                    "the port's own machine"},
            {"/proc/mounts", "houdini", "the translator's own mount"},
            {"/proc/mounts", "aopc", "the port's own mounts"},
    };

    /**
     * The directories whose listings carry the port's own names.
     *
     * A walk of /system/lib64 finds "libhoudini.so", a walk of /system/xbin
     * finds "su", and a walk of /data finds the module's own directory.
     * Every one of them is on the list every anti-cheat walks a device for.
     */
    private static final String[] PORT_DIRS = {
            "/system/lib64", "/system/xbin", "/system/bin", "/data",
            "/data/local/tmp",
            // The vendor tree.  The anti-cheat's own helper processes walk
            // it (measured 2026-12-15: the host's binaries open
            // /vendor/lib64, /vendor/lib64/egl and /vendor/lib64/hw), and
            // the guest's own readdir of it is not redirected -- only
            // /system/lib64 is -- so the games see the host's drivers.
            "/vendor/lib64", "/vendor/lib64/egl", "/vendor/lib64/hw",
    };

    /**
     * The names that must not be in a listing the app reads.
     *
     * The port's own list, copied here so the app can say what it did NOT
     * see.  The app cannot read the port's list -- the paths live in
     * /system/etc/aopc/policy.paths, which the policy hides from the app on
     * purpose -- so the app carries its own copy, and the copy is what the
     * measurement is checked against.
     *
     * A rule hides the NAME too, not only the path: the kernel's listing
     * compares the entry's own path, so a rule for /system/bin/tinymix keeps
     * "tinymix" out of the listing of /system/bin as well.
     */
    private static final String[] HIDDEN_NAMES = {
            "houdini", "houdini64", "aopchd64", "init.houdini.rc", "libhoudini.so",
            "libhoudini_o.so", "libnb.so", "libnbaio.so", "libnblog.so",
            // "libtcb.so" is the translator's companion under its OLD name.
            // The file is installed as "libdvb.so" now (the donor's own
            // string is patched to that name), so the old name is not on the
            // port at all and this list says so.  The new name is NOT here:
            // the kernel's path policy cannot hide it -- a rule would refuse
            // the translator's own load inside the app process -- and the
            // guest's own view of it is closed by the shim's guest filter.
            "libnb_patch.so", "libtcb.so", "su", "ksud", "magisk", "busybox",
            "overlay_remounter", "debug_ramdisk", "aopc-spoof", "aopc-guest",
            "aopc-spoof.log", "aopc-spoof.armed", ".aopc-maps",
            "libclcore_x86.bc", "tinycap", "tinyhostless", "tinymix",
            "tinypcminfo", "tinyplay",
            // The port's own GRAPHICS stack.  These are in the list so
            // that the instrument MEASURES them: they are the names of the
            // host's real GPU drivers and of the port's own GL stack, and
            // a walk of the vendor tree finds them.
            //
            // The four HOST DRIVERS are hidden now: the path policy has a
            // rule for each of them, because the guest uses
            // vulkan.adreno.so and never opens them.  The port's own GL
            // STACK is not hidden and cannot be: the guest's own process
            // opens the EGL and the driver BY PATH, so a rule that reached
            // them would take the guest's graphics with it.  The
            // anti-cheat's rule set names none of them
            // (docs/codm/README.md).  They are here because an open item
            // that is not measured is an open item that is forgotten.
            "vulkan.amd.so", "vulkan.intel.so", "vulkan.nouveau.so",
            "libdrm_amdgpu.so", "libgallium_dri.so",
            "libEGL_mesa.so", "libGLESv2_mesa.so",
            "gralloc.minigbm.so", "mapper.minigbm.so",
    };

    /**
     * The paths the module's blocker denies to the app.
     *
     * These are the port's own: the translator's own folder, the
     * binfmt_misc handlers the port registers and a phone does not, and the
     * root solution's own directories.  The answer the app gets must be "not
     * there" -- on BOTH sides of the bridge, and the two have to agree.
     *
     * The second field says where the path must not be visible:
     *
     *   both   neither the app's libc nor the guest may see it
     *   host   the app's libc only.  The port's own arm64 library
     *          directory is one of those: the guest's loader opens it (that
     *          is where the guest's libc is), so a rule that reached the
     *          guest would take the game's own libraries with it.
     */
    private static final String[][] BLOCKED_PATHS = {
            {"/system/etc/aopc", "both"},
            {"/proc/sys/fs/binfmt_misc", "both"},
            {"/data/user/0/me.weishu.kernelsu", "both"},
            {"/data/user_de/0/me.weishu.kernelsu", "both"},
            {"/system/xbin/su", "both"},
            {"/system/bin/aopchd64", "both"},
            {"/system/bin/houdini64", "both"},
            {"/system/lib64/arm64", "host"},
            // The anti-cheat's own RULE paths that exist on this port
            // (docs/codm/data/ace-paths-present-on-port.tsv): a rule
            // fires on a path that is THERE, and the rule set is delivered
            // by the server, so a path the port cannot hide is a path the
            // rule can find.  The directories stand in for the files the
            // rules name, because the question is whether the app can see
            // the place at all.
            {"/proc/sys/dev/mac_hid", "both"},
            {"/sys/kernel/debug/x86", "both"},
            {"/sys/module/pcmcia_core", "both"},
            {"/sys/module/pcmcia_rsrc", "both"},
            {"/sys/module/yenta_socket", "both"},
            {"/sys/module/snd_intel_sdw_acpi", "both"},
            {"/sys/module", "both"},
            {"/sys/devices/virtual/dmi", "both"},
            {"/sys/firmware/efi", "both"},
            {"/system/framework/oat/x86", "both"},
            {"/vendor/firmware/intel", "both"},
    };

    /**
     * The interpreter's path, as the GAMES can read it.
     *
     * The translator's registration strings live in /system/etc/aopc/, the
     * port's own directory, and the path policy hides that directory from
     * every package on the app list: the strings name the interpreter, and
     * the interpreter's path is the one the anti-cheat's own rule set
     * names (the rule YYX-CloudInstanPlay, id 45).
     *
     * They used to live in /system/etc/houdini/, which was visible to the
     * games: it held the guest's own /proc/cpuinfo, and the translator's
     * blob hardcodes the path, so neither the name nor the path could be
     * changed.  The bridge rewrites that path in memory now (the libnb
     * patch 0009) and the file moved with it, so the directory that named
     * the translator is not in the image any more.
     *
     * Measured on the port, 2026-12-12: the file named /system/bin/houdini64
     * then, which is exactly the path the anti-cheat's rule set names, and
     * the game read it (stat, open and listing all "there").  The rename
     * changed the name and the strings moved into the port's own
     * directory, which the policy hides.
     */
    private String interpreterPathReport() {
        StringBuilder out = new StringBuilder();
        String[] files = {
                "/system/etc/aopc/arm64_dyn",
                "/system/etc/aopc/arm64_exe",
        };
        for (String file : files) {
            /* The armed view first: the policy's rule for the directory is
             * what decides whether the strings can be read at all, and init
             * reads them as root, which the policy never filters. */
            if (!armedPathThere(file)) {
                out.append(file).append(" armed=absent -- the policy hides it"
                        + " from every package on the app list");
                out.append('\n');
                continue;
            }
            String text;
            try {
                text = new String(java.nio.file.Files.readAllBytes(
                        java.nio.file.Paths.get(file)), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                out.append(file).append(": the app cannot read it (")
                        .append(t.getClass().getSimpleName()).append(")");
                out.append('\n');
                continue;
            }
            /* ":arm64_dyn:M::<magic>::<path>:P" -- the path is the field
             * after the LAST "::". */
            String path = "";
            int at = text.lastIndexOf("::");
            if (at >= 0) {
                path = text.substring(at + 2).trim();
                int end = path.indexOf(':');
                if (end > 0) {
                    path = path.substring(0, end);
                }
            }
            out.append(file).append(" names ")
                    .append(path.isEmpty() ? "(nothing)" : path);
            if (path.equals("/system/bin/houdini64")) {
                out.append(" -- the path the anti-cheat's own rule set names"
                        + " (id 45), and the games can read this file");
            } else if (path.startsWith("/system/bin/")) {
                out.append(" -- the port's own name, in a file the games can read");
            }
            out.append('\n');
        }
        return out.toString().trim();
    }

    /**
     * The input devices the games may see.
     *
     * The port's own touch screen is a VIRTUAL device -- the framework made
     * it, and it carries the tablet's name -- and the mouse the device test
     * creates is another one.  A device the games can open is a device they
     * can name, and the name is what an anti-cheat's rule set looks for.
     *
     * A phone's app cannot read /dev/input: the stock SELinux policy lets
     * only the input service open an event node.  This port runs
     * permissive, so the answer has to be measured and not assumed.
     *
     * Everything here is asked of the SHELL itself, and not of a helper:
     * the kernel's rule arms a process by its uid, so a child (ls, cat) is
     * armed as this app as well.  The shell's own builtins -- the test, the
     * glob, the redirection -- are that same armed process, so the answer
     * is the ARMED view: what the port hides from an armed app.  The
     * games' view is measured from the host, where each package is asked
     * with its own uid: tools/check-app-list-view.sh.
     */
    private String inputReport() {
        StringBuilder out = new StringBuilder();
        int leaks = 0;
        StringBuilder detail = new StringBuilder();

        String devInput = armedListing("/dev/input");
        String bus = armedShell("if [ -r /proc/bus/input/devices ]; then "
                + "while read -r line; do echo \"$line\"; done < /proc/bus/input/devices; "
                + "else echo __GONE__; fi");
        String cls = armedListing("/sys/class/input");

        if (!devInput.startsWith("__NO_DIR__") && !devInput.isEmpty()) {
            leaks++;
            detail.append("/dev/input armed=").append(devInput.replace('\n', ' ')).append('\n');
        }
        if (!bus.isEmpty() && !bus.startsWith("__GONE__")) {
            leaks++;
            detail.append("/proc/bus/input/devices armed=there [")
                   .append(bus.replace('\n', ' ')).append("]\n");
        }
        if (!cls.startsWith("__NO_DIR__") && !cls.isEmpty()) {
            leaks++;
            detail.append("/sys/class/input armed=").append(cls.replace('\n', ' ')).append('\n');
        }

        out.append(leaks).append(" leak(s)\n");
        out.append(detail);
        return out.toString();
    }

    /**
     * The app's own DEVICE LIST: the framework's half of the blindfold.
     *
     * <p>The framework keeps the mouse and the keyboard out of a blindfolded
     * app's list of devices, and that list is what a game asks for.  The
     * dispatcher's half of the blindfold is measured elsewhere (a click
     * becomes a tap); this is the half the app itself reads.
     *
     * <p>The VIRTUAL keyboard is in every list on every device and it is not a
     * leak: the framework leans on it as its fallback (patch 0048).
     */
    private String deviceListReport() {
        InputManager manager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (manager == null) {
            return "the input service is not there";
        }
        int[] ids = manager.getInputDeviceIds();
        StringBuilder out = new StringBuilder();
        int mice = 0;
        int keyboards = 0;
        for (int id : ids) {
            InputDevice device = manager.getInputDevice(id);
            if (device == null) {
                continue;
            }
            int sources = device.getSources();
            // The class, not the bit: a touch screen carries the pointer class too,
            // so the source bit alone would call the tablet's panel a mouse.
            int cls = sources & InputDevice.SOURCE_CLASS_MASK;
            boolean pointing = cls == InputDevice.SOURCE_CLASS_POINTER
                    || cls == InputDevice.SOURCE_CLASS_POSITION;
            boolean mouse = pointing && (sources & InputDevice.SOURCE_TOUCHSCREEN) == 0;
            // The virtual keyboard's id is -1; the constant is hidden from the SDK.
            boolean keyboard = (sources & InputDevice.SOURCE_KEYBOARD) != 0 && id != -1;
            mice += mouse ? 1 : 0;
            keyboards += keyboard ? 1 : 0;
            out.append(id).append(": ").append(device.getName())
                    .append(mouse ? " [MOUSE]" : "")
                    .append(keyboard ? " [KEYBOARD]" : "").append('\n');
        }
        return out.append(ids.length).append(" device(s), ").append(mice)
                .append(" mouse(s), ").append(keyboards).append(" keyboard(s)")
                .append(mice == 0 && keyboards == 0 ? " -- a tablet's list\n" : "\n")
                .toString();
    }

    /** The names an armed process sees in a directory, or a marker. */
    private String armedListing(String dir) {
        String out = nativeGameShell(MEASURED_PKG,
                "if [ -d " + dir + " ]; then for f in " + dir + "/*; do echo \"$f\"; done; "
                + "else echo __NO_DIR__; fi");
        return out.trim();
    }

    /** A command run as an armed process. */
    private String armedShell(String script) {
        return nativeGameShell(MEASURED_PKG, script).trim();
    }

    /**
     * The blocker: what the app must not see, on both sides.
     *
     * The port's own rule hides a path from the games, and the GAMES'
     * view is the answer that counts: a path the games can open is a
     * hole.  The armed view is what the app can measure, and it is printed
     * as well, because the two differ where the instrument holds an
     * exception -- it may read the translator's runner, the games may not.
     */
    private String blockerReport() {
        StringBuilder out = new StringBuilder();
        int leaks = 0;
        for (String[] entry : BLOCKED_PATHS) {
            String path = entry[0];
            String where = entry[1];

            // "both": neither the app nor the guest may see it.  "host":
            // the app's libc only -- the guest's own loader opens it, so
            // the rule is held to the app -- and the instrument's own view
            // IS the app's view.
            boolean armedThere = armedPathThere(path);
            boolean hostThere = new File(path).exists();
            boolean bad = where.equals("both") ? armedThere : hostThere;

            StringBuilder line = new StringBuilder();
            line.append(path).append(" armed=").append(armedThere ? "there" : "absent");
            line.append(" host=").append(hostThere ? "there" : "absent");
            if (bad && isRunner(path)) {
                /* The runner is the port's own exception: the policy holds it
                 * for this app, and the games' view of it is measured from
                 * the host (tools/check-app-list-view.sh). */
                line.append(" -- the port's own exception (the instrument runs it)");
            } else if (bad) {
                leaks++;
                line.append(" LEAK");
                line.append(where.equals("both") ? " -- app and guest" : " -- app's libc");
            } else {
                line.append(" clean");
            }
            out.append(line).append('\n');
        }
        blockerLeaks = leaks;
        return leaks + " leak(s)\n" + out;
    }

    /**
     * The one hole a path rule does not close on its own.
     *
     * execve() does not go through libc's open(): a path that is hidden from
     * a listing and refused by an open can still be RUN.  The root binary is
     * the one that matters -- on a phone it is not there at all, and here it
     * is a setuid-root binary the game would not even have to guess.
     */
    private String blockerExecReport() {
        String answer = nativeGuestExec("/system/xbin/su");
        boolean ran = answer.endsWith("exec-ok");
        if (ran) blockerLeaks++;
        return answer + (ran ? " LEAK -- the guest ran the root binary"
                             : " clean -- the root binary cannot be run");
    }

    /**
     * The port's own files, as the HOST sees them.
     *
     * The Java read goes through libc -- the host's own open -- which is
     * where the module's host filter sits.  The native read goes through
     * the translator's dispatcher, which is where the guest filter sits.
     * Two readings of one file, one from each side.
     */
    private static String readHostFile(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * The names of a directory, as the HOST sees them.
     *
     * The host's listing goes through libc's readdir and opendir, which is
     * where the module's host filter sits.
     */
    private static java.util.List<String> listHostDir(String path) {
        java.util.List<String> names = new java.util.ArrayList<>();
        try {
            String[] listed = new File(path).list();
            if (listed == null) {
                return names;
            }
            java.util.Arrays.sort(listed);
            names.addAll(java.util.Arrays.asList(listed));
        } catch (Throwable t) {
            // nothing to report
        }
        return names;
    }

    /**
     * The first few names of a listing, in brackets.
     *
     * A count says whether a listing was filtered; the names say what came
     * through, and a listing that comes back with one name and the rest of
     * the directory missing is a different thing from a listing that comes
     * back empty.
     */
    private static String firstNames(java.util.List<String> names) {
        if (names.isEmpty()) {
            return "[] ";
        }
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < names.size() && i < 6; i++) {
            if (i > 0) out.append(',');
            out.append(names.get(i));
        }
        if (names.size() > 6) {
            out.append(",...");
        }
        return out.append(']').append(' ').toString();
    }

    /**
     * The port's own files: what each side sees, and what leaked.
     *
     * One line per file: the path, the guest's reading, and then the leak
     * -- the string that must not be there and IS there, with what it is,
     * so a failure says what leaked and which side leaked it.
     */
    private String portFilesReport() {
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        for (String[] entry : PORT_FILES) {
            unique.add(entry[0]);
        }
        String[] asked = unique.toArray(new String[0]);

        java.util.Map<String, String> guestText = new java.util.HashMap<>();
        for (String line : nativeGuestFiles(asked).split("\n")) {
            int first = line.indexOf(':');
            if (first < 0) continue;
            int second = line.indexOf(':', first + 1);
            if (second < 0) continue;
            guestText.put(line.substring(0, first), line.substring(second + 1));
        }

        StringBuilder out = new StringBuilder();
        int leaks = 0;
        for (String[] entry : PORT_FILES) {
            String path = entry[0];
            String mustNot = entry[1];
            String what = entry[2];
            String hostText = readHostFile(path);
            String guestReading = guestText.get(path);

            StringBuilder line = new StringBuilder();
            line.append(path).append(' ');
            if (guestReading == null) {
                line.append("guest=(not read) ");
            } else {
                line.append("guest=").append(guestReading.length() > 60
                        ? guestReading.substring(0, 60) + "..." : guestReading);
                line.append(' ');
            }

            boolean hostHas = hostText.contains(mustNot);
            boolean guestHas = guestReading != null && guestReading.contains(mustNot);
            if (hostHas || guestHas) {
                leaks++;
                line.append("LEAK: ").append(mustNot).append(" (").append(what)
                        .append(')');
                if (hostHas && !guestHas) {
                    line.append(" -- host only");
                } else if (!hostHas && guestHas) {
                    line.append(" -- guest only");
                } else {
                    line.append(" -- both sides");
                }
            } else {
                line.append("clean");
            }
            out.append(line).append('\n');
        }
        fileLeaks = leaks;
        return leaks + " leak(s)\n" + out;
    }

    /**
     * The kernel's own name, as this process sees it.
     *
     * The port's release string and the port's machine are the two
     * answers that say "this is not a phone", and they are not in any
     * file: they come from uname(2), which every app can call.  The
     * kernel answers them with the phone's values for the apps the
     * port arms (aopc_release= and aopc_fake_uname), and with the
     * port's own for everything else.
     *
     * This is the app's own view -- the same process a game runs in.
     */
    private String unameNameReport() {
        String release = unameRelease();
        String machine = unameMachine();
        StringBuilder out = new StringBuilder();
        int leaks = 0;

        if (release.contains("7.3.11-android17")) {
            leaks++;
            out.append("uname.release ").append(release)
                    .append(" LEAK: 7.3.11-android17 (the port's own kernel)");
        } else {
            out.append("uname.release ").append(release).append(" clean");
        }
        out.append('\n');

        if ("x86_64".equals(machine)) {
            leaks++;
            out.append("uname.machine ").append(machine)
                    .append(" LEAK: x86_64 (the port's own machine)");
        } else {
            out.append("uname.machine ").append(machine).append(" clean");
        }

        unameLeaks = leaks;
        return leaks + " leak(s)\n" + out;
    }

    /**
     * The directories whose listings carry the port's own names.
     *
     * Both sides are asked: the host's through libc's readdir, the guest's
     * through the translator's dispatcher.  The names that must not be
     * there are the module's own list, and the report says which of them
     * each side still shows.
     */
    private String portDirsReport() {
        StringBuilder out = new StringBuilder();
        int leaks = 0;
        for (String dir : PORT_DIRS) {
            java.util.List<String> host = listHostDir(dir);
            // The armed listing is the one the app can measure: the
            // instrument holds an exception for the translator's runner, so
            // its own listing shows the runner and the games' does not.
            java.util.List<String> armed = armedListDir(dir);
            java.util.List<String> guest = new java.util.ArrayList<>();
            for (String line : nativeGuestList(dir).split("\n")) {
                String name = line.trim();
                if (!name.isEmpty()) {
                    guest.add(name);
                }
            }

            StringBuilder line = new StringBuilder();
            line.append(dir).append(" host=").append(host.size())
                    .append(" guest=").append(guest.size())
                    .append(" armed=").append(armed.size());
            /* The first few names each side sees: the counts say whether a
             * listing was filtered, and the names say what came through. */
            line.append("  host:").append(firstNames(host));
            line.append("  guest:").append(firstNames(guest));
            java.util.List<String> found = new java.util.ArrayList<>();
            for (String name : HIDDEN_NAMES) {
                if (armed.contains(name)) {
                    found.add(name + " (games)");
                }
            }
            if (found.isEmpty()) {
                line.append(" clean");
            } else {
                leaks++;
                line.append(" LEAK: ");
                for (int i = 0; i < found.size(); i++) {
                    if (i > 0) line.append(", ");
                    line.append(found.get(i));
                }
            }
            out.append(line).append('\n');
        }
        dirLeaks = leaks;
        return leaks + " leak(s)\n" + out;
    }
}
