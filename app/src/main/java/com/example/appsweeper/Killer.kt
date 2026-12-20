package com.example.appsweeper

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.AlarmClock
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import java.util.concurrent.TimeUnit

data class AppItem(
    val pkg: String,
    val label: String,
    val isSystem: Boolean
)

data class RamInfo(val usedBytes: Long, val totalBytes: Long) {
    val percent: Int get() = if (totalBytes == 0L) 0 else ((usedBytes * 100) / totalBytes).toInt()
    val freeBytes: Long get() = totalBytes - usedBytes
}

object Killer {

    /** Packages that must never be touched, whatever the user picks. */
    private val alwaysProtected = setOf(
        "android",
        "com.android.systemui",
        "com.android.phone",
        "com.android.providers.telephony",
        "com.android.server.telecom",
        "com.android.settings", // the sweep drives this app, so it must stay alive
        "com.google.android.gms",
        "com.google.android.gsf"
    )

    /** Package names only ever contain these characters; anything else is refused. */
    private val PKG_RE = Regex("[A-Za-z0-9_.]+")

    fun ram(ctx: Context): RamInfo {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return RamInfo(mi.totalMem - mi.availMem, mi.totalMem)
    }

    private fun protectedPackages(ctx: Context): Set<String> {
        val set = alwaysProtected.toMutableSet()
        set += ctx.packageName
        val pm = ctx.packageManager

        // Current home launcher
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName?.let { set += it }

        // Current keyboard
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')?.let { set += it }
        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .enabledInputMethodList.forEach { set += it.packageName }

        // The device's own Settings app (name differs on some phones)
        try {
            pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName?.let { set += it }
        } catch (e: Exception) {
        }

        // Force-stopping these breaks calls, texts and wake-up alarms, so they are never targeted.
        try {
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager)
                .defaultDialerPackage?.let { set += it }
        } catch (e: Exception) {
        }
        try {
            Telephony.Sms.getDefaultSmsPackage(ctx)?.let { set += it }
        } catch (e: Exception) {
        }
        try {
            pm.queryIntentActivities(Intent(AlarmClock.ACTION_SHOW_ALARMS), 0)
                .forEach { set += it.activityInfo.packageName }
        } catch (e: Exception) {
        }

        return set
    }

    /**
     * Apps that are currently "launched" i.e. not in the stopped state.
     * System apps are only listed when they have a launcher icon, which keeps
     * background system components (WebView, NFC, providers...) out of reach.
     */
    fun launchedApps(ctx: Context): List<AppItem> {
        val pm = ctx.packageManager
        val protectedSet = protectedPackages(ctx)
        return pm.getInstalledApplications(0)
            .filter { (it.flags and ApplicationInfo.FLAG_STOPPED) == 0 }
            .filter { it.packageName !in protectedSet }
            .filter {
                (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                    pm.getLaunchIntentForPackage(it.packageName) != null
            }
            .map {
                AppItem(
                    pkg = it.packageName,
                    label = pm.getApplicationLabel(it).toString(),
                    isSystem = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * Close several apps. Returns the packages that could NOT be closed.
     *
     * With root the result is real (one `su` session, 30 s limit, exit code and
     * per-app failures are checked). Without root, killBackgroundProcesses()
     * returns nothing, so Android gives no way to know whether it worked:
     * only refused (protected / invalid) packages are reported.
     */
    fun killAll(ctx: Context, pkgs: List<String>, useRoot: Boolean): List<String> {
        if (pkgs.isEmpty()) return emptyList()
        val protectedSet = protectedPackages(ctx)
        val refused = pkgs.filter { it in protectedSet || !PKG_RE.matches(it) }
        val ok = pkgs.filter { it !in refused }
        if (ok.isEmpty()) return refused
        val notClosed = if (useRoot) rootForceStop(ok) else softKill(ctx, ok)
        return refused + notClosed
    }

    fun kill(ctx: Context, pkg: String, useRoot: Boolean): Boolean =
        killAll(ctx, listOf(pkg), useRoot).isEmpty()

    private fun softKill(ctx: Context, pkgs: List<String>): List<String> {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val failed = mutableListOf<String>()
        pkgs.forEach {
            try {
                am.killBackgroundProcesses(it)
            } catch (e: Exception) {
                failed += it
            }
        }
        return failed
    }

    /** Input must already be validated against PKG_RE. */
    private fun rootForceStop(pkgs: List<String>): List<String> {
        return try {
            val p = Runtime.getRuntime().exec("su")
            p.outputStream.bufferedWriter().use { w ->
                pkgs.forEach { w.write("am force-stop $it >/dev/null 2>&1 || echo $it\n") }
                w.write("exit\n")
            }
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroy()
                pkgs
            } else if (p.exitValue() != 0) {
                pkgs // su refused or failed
            } else {
                val bad = p.inputStream.bufferedReader().readLines().map { it.trim() }.toSet()
                pkgs.filter { it in bad }
            }
        } catch (e: Exception) {
            pkgs
        }
    }

    fun labelOf(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    data class SweepResult(val attempted: Int, val failed: List<AppItem>)

    /** Run a full sweep using the saved settings. Used by both the button and the alarms. */
    fun sweep(ctx: Context, fromUi: Boolean = false): SweepResult {
        val s = Store(ctx)
        val exceptions = s.exceptions()
        val custom = s.customList()
        val targets = launchedApps(ctx).filter { app ->
            val typeOk = (app.isSystem && s.includeSystem) || (!app.isSystem && s.includeUser)
            val listOk = if (s.useCustomList) app.pkg in custom else true
            typeOk && listOk && app.pkg !in exceptions
        }
        s.lastRun = System.currentTimeMillis()
        s.lastRunCount = targets.size
        s.lastNote = ""

        // True force-stop through the Accessibility service (runs in the background, reports later)
        if (s.useAccessibility && targets.isNotEmpty() &&
            ForceStopService.enqueue(targets.map { it.pkg }, fromUi)
        ) {
            s.setFailed(emptySet())
            return SweepResult(targets.size, emptyList())
        }

        val failedPkgs = killAll(ctx, targets.map { it.pkg }, s.useRoot).toSet()
        val failed = targets.filter { it.pkg in failedPkgs }
        s.setFailed(failed.map { it.pkg }.toSet())
        if (s.useAccessibility && !ForceStopService.isRunning()) {
            s.lastNote = "Accessibility is switched on here but the service is off, so only background processes were closed."
        }
        return SweepResult(targets.size, failed)
    }
}
