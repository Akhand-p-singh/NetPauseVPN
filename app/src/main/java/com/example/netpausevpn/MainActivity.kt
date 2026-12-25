package com.example.netpausevpn

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class AppRow(val pkg: String, val label: String, val system: Boolean)

/** Saved settings. */
object Store {
    private fun p(c: Context) = c.getSharedPreferences("np", Context.MODE_PRIVATE)
    fun strs(c: Context, k: String): Set<String> = HashSet(p(c).getStringSet(k, emptySet()) ?: emptySet())
    fun putStrs(c: Context, k: String, v: Set<String>) = p(c).edit().putStringSet(k, HashSet(v)).apply()
    fun bool(c: Context, k: String, d: Boolean) = p(c).getBoolean(k, d)
    fun putBool(c: Context, k: String, v: Boolean) = p(c).edit().putBoolean(k, v).apply()
    fun int(c: Context, k: String, d: Int) = p(c).getInt(k, d)
    fun putInt(c: Context, k: String, v: Int) = p(c).edit().putInt(k, v).apply()

    fun timers(c: Context): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (s in strs(c, "timers")) {
            val i = s.lastIndexOf('|')
            val t = if (i > 0) s.substring(i + 1).toLongOrNull() else null
            if (t != null) out[s.substring(0, i)] = t
        }
        return out
    }
    fun putTimers(c: Context, m: Map<String, Long>) =
        putStrs(c, "timers", m.map { "${it.key}|${it.value}" }.toSet())
}

/** Decides which apps should be blocked and tells the VPN service to apply it. */
object Logic {
    @Volatile var lastError: String = ""

    fun prepared(c: Context): Boolean = try { VpnService.prepare(c) == null } catch (e: Throwable) { false }

    fun scheduleActive(c: Context): Boolean {
        if (!Store.bool(c, "schedOn", false)) return false
        val s = Store.int(c, "schedStart", 22 * 60)
        val e = Store.int(c, "schedEnd", 7 * 60)
        val cal = Calendar.getInstance()
        val now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return when {
            s == e -> false
            s < e -> now in s until e
            else -> now >= s || now < e      // overnight, e.g. 22:00 to 07:00
        }
    }

    private fun expireTimers(c: Context) {
        val now = System.currentTimeMillis()
        val t = Store.timers(c)
        val done = t.filterValues { it <= now }.keys
        if (done.isNotEmpty()) {
            Store.putStrs(c, "blocked", Store.strs(c, "blocked") - done)
            Store.putTimers(c, t - done)
        }
    }

    fun effective(c: Context): Set<String> {
        if (!Store.bool(c, "master", true)) return emptySet()
        val b = Store.strs(c, "blocked")
        return if (scheduleActive(c)) b + Store.strs(c, "sched") else b
    }

    @Synchronized
    fun sync(c: Context) {
        val app = c.applicationContext
        try {
            expireTimers(app)
            scheduleNext(app)
            if (!prepared(app)) return
            if (effective(app).isEmpty() && !BlockService.active) return
            app.startForegroundService(Intent(app, BlockService::class.java))
        } catch (e: Throwable) {
            lastError = e.toString().take(300)
        }
    }

    private fun nextAt(min: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, min / 60)
        cal.set(Calendar.MINUTE, min % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun scheduleNext(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            c, 0, Intent(c, TickReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val times = ArrayList<Long>(Store.timers(c).values)
        if (Store.bool(c, "schedOn", false)) {
            times.add(nextAt(Store.int(c, "schedStart", 22 * 60)))
            times.add(nextAt(Store.int(c, "schedEnd", 7 * 60)))
        }
        val next = times.minOrNull()
        if (next == null) { am.cancel(pi); return }
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
    }
}

/**
 * Local "sinkhole" VPN. Only the paused apps are routed into it, and their
 * traffic is never forwarded anywhere, so they lose internet. All other apps
 * bypass it completely.
 */
class BlockService : VpnService() {
    companion object { @Volatile var active = false }

    private var tun: ParcelFileDescriptor? = null

    private fun closeTun() {
        try { tun?.close() } catch (e: Exception) {}
        tun = null
        active = false
    }

    private fun note(n: Int): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("np", "Blocking status", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "np")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("NetPause VPN")
            .setContentText("$n app(s) paused")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val want = Logic.effective(this)
        try { startForeground(1, note(want.size)) } catch (e: Throwable) {}

        var fresh: ParcelFileDescriptor? = null
        if (want.isNotEmpty()) {
            try {
                val b = Builder()
                    .setSession("NetPause VPN")
                    .addAddress("10.111.222.1", 32)
                    .addRoute("0.0.0.0", 0)
                    .addAddress("fd00:1:fd00:1:fd00:1:fd00:1", 128)
                    .addRoute("::", 0)
                var n = 0
                for (p in want) {
                    try { b.addAllowedApplication(p); n++ } catch (e: Exception) {}
                }
                // Never establish with zero apps: that would capture every app.
                if (n > 0) {
                    fresh = b.establish()
                    Logic.lastError =
                        if (fresh == null) "VPN permission missing. Tap Allow VPN." else ""
                }
            } catch (e: Throwable) {
                Logic.lastError = e.toString().take(300)
            }
        }

        closeTun()
        tun = fresh
        active = fresh != null
        if (fresh == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // The user disconnected us or another VPN took over.
        closeTun()
        Store.putBool(this, "master", false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        closeTun()
        super.onDestroy()
    }
}

/** Fires when a timer ends, the daily schedule starts/stops, or the phone boots. */
class TickReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        Logic.sync(c)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }
}

private fun hm(min: Int) = String.format(Locale.US, "%02d:%02d", min / 60, min % 60)

@Composable
fun Screen() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var prepared by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<AppRow>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var dialogApp by remember { mutableStateOf<AppRow?>(null) }
    var showSched by remember { mutableStateOf(false) }

    fun changed() { tick++; Logic.sync(ctx) }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            Store.putBool(ctx, "master", true)
            changed()
        }
    }

    // Load installed apps once.
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.getInstalledApplications(0)
                .filter { it.packageName != ctx.packageName }
                .map {
                    AppRow(
                        it.packageName,
                        pm.getApplicationLabel(it).toString(),
                        (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    )
                }
                .sortedBy { it.label.lowercase() }
        }
    }

    // Watch VPN status and background changes (timers, schedule).
    LaunchedEffect(Unit) {
        var was = false
        var sig = 0
        while (true) {
            prepared = Logic.prepared(ctx)
            if (prepared && !was) Logic.sync(ctx)
            was = prepared
            active = BlockService.active
            err = Logic.lastError
            val s = Store.strs(ctx, "blocked").hashCode() + Store.strs(ctx, "timers").hashCode() +
                    (if (Logic.scheduleActive(ctx)) 1 else 0) +
                    (if (Store.bool(ctx, "master", true)) 2 else 0)
            if (s != sig) { sig = s; tick++ }
            delay(1000)
        }
    }

    val blocked = remember(tick) { Store.strs(ctx, "blocked") }
    val sched = remember(tick) { Store.strs(ctx, "sched") }
    val timers = remember(tick) { Store.timers(ctx) }
    val master = remember(tick) { Store.bool(ctx, "master", true) }
    val schedOn = remember(tick) { Store.bool(ctx, "schedOn", false) }
    val schedStart = remember(tick) { Store.int(ctx, "schedStart", 22 * 60) }
    val schedEnd = remember(tick) { Store.int(ctx, "schedEnd", 7 * 60) }
    val schedNow = remember(tick) { Logic.scheduleActive(ctx) }
    val shown = remember(apps, query, showSystem) {
        apps.filter {
            (showSystem || !it.system) &&
                (query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true))
        }
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.US) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("NetPause VPN", style = MaterialTheme.typography.headlineSmall)

        when {
            !prepared -> Button(onClick = {
                val i = try { VpnService.prepare(ctx) } catch (e: Throwable) { null }
                if (i != null) vpnLauncher.launch(i) else changed()
            }) { Text("Allow VPN (needed once)") }
            active -> Text("Blocking is active", color = MaterialTheme.colorScheme.primary)
            else -> Text("Ready. No app is paused right now.", color = MaterialTheme.colorScheme.primary)
        }
        if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (master) "Blocking is ON" else "Everything resumed")
                Text(
                    if (master) "Turn off to give all apps internet back"
                    else "Turn on to pause your chosen apps again",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = master, onCheckedChange = { Store.putBool(ctx, "master", it); changed() })
        }

        TextButton(onClick = { showSched = true }) {
            Text(
                if (schedOn) "Daily schedule: ${hm(schedStart)} to ${hm(schedEnd)}" +
                    (if (schedNow) " (active now)" else "")
                else "Daily schedule: off"
            )
        }

        OutlinedTextField(
            value = query, onValueChange = { query = it },
            label = { Text("Search apps") }, singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = showSystem, onCheckedChange = { showSystem = it })
            Text("Show system apps")
        }

        val rowUi: @Composable (AppRow) -> Unit = { row ->
            val icon = remember(row.pkg) {
                try {
                    ctx.packageManager.getApplicationIcon(row.pkg).toBitmap(96, 96).asImageBitmap()
                } catch (e: Throwable) { null }
            }
            val until = timers[row.pkg]
            val note = when {
                until != null && row.pkg in blocked -> "Paused until ${timeFmt.format(Date(until))}"
                row.pkg in blocked -> "Paused"
                row.pkg in sched && schedNow && master -> "Paused by schedule"
                row.pkg in sched -> "In daily schedule"
                else -> row.pkg
            }
            Row(
                Modifier.fillMaxWidth().clickable { dialogApp = row }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) Image(icon, null, Modifier.size(40.dp))
                else Spacer(Modifier.size(40.dp))
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(row.label, maxLines = 1)
                    Text(note, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
                Switch(
                    checked = row.pkg in blocked,
                    onCheckedChange = { on ->
                        Store.putStrs(ctx, "blocked", if (on) blocked + row.pkg else blocked - row.pkg)
                        Store.putTimers(ctx, timers - row.pkg)
                        changed()
                    }
                )
            }
        }
        val top = shown.filter { it.pkg in blocked || it.pkg in sched }
        val rest = shown.filter { it.pkg !in blocked && it.pkg !in sched }
        LazyColumn(Modifier.fillMaxSize()) {
            if (top.isNotEmpty()) {
                item(key = "#top") {
                    Text(
                        "Paused or scheduled (${top.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
            items(top, key = { it.pkg }) { rowUi(it) }
            item(key = "#rest") {
                Text(
                    "Other apps (${rest.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            items(rest, key = { it.pkg }) { rowUi(it) }
        }
    }

    // Per-app options: timer and schedule membership.
    dialogApp?.let { a ->
        AlertDialog(
            onDismissRequest = { dialogApp = null },
            confirmButton = { TextButton(onClick = { dialogApp = null }) { Text("Close") } },
            title = { Text(a.label) },
            text = {
                Column {
                    Text("Pause internet for:")
                    Row {
                        listOf(15, 30, 60, 120).forEach { m ->
                            TextButton(onClick = {
                                Store.putStrs(ctx, "blocked", blocked + a.pkg)
                                Store.putTimers(ctx, timers + (a.pkg to System.currentTimeMillis() + m * 60_000L))
                                changed()
                                dialogApp = null
                            }) { Text(if (m < 60) "${m}m" else "${m / 60}h") }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = a.pkg in sched,
                            onCheckedChange = { on ->
                                Store.putStrs(ctx, "sched", if (on) sched + a.pkg else sched - a.pkg)
                                changed()
                            }
                        )
                        Text("Include in daily schedule")
                    }
                }
            }
        )
    }

    // Daily schedule settings.
    if (showSched) {
        AlertDialog(
            onDismissRequest = { showSched = false },
            confirmButton = { TextButton(onClick = { showSched = false }) { Text("Done") } },
            title = { Text("Daily schedule") },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Enabled", Modifier.weight(1f))
                        Switch(checked = schedOn, onCheckedChange = { Store.putBool(ctx, "schedOn", it); changed() })
                    }
                    TextButton(onClick = {
                        TimePickerDialog(ctx, { _, h, m ->
                            Store.putInt(ctx, "schedStart", h * 60 + m); changed()
                        }, schedStart / 60, schedStart % 60, true).show()
                    }) { Text("Pause from: ${hm(schedStart)}") }
                    TextButton(onClick = {
                        TimePickerDialog(ctx, { _, h, m ->
                            Store.putInt(ctx, "schedEnd", h * 60 + m); changed()
                        }, schedEnd / 60, schedEnd % 60, true).show()
                    }) { Text("Resume at: ${hm(schedEnd)}") }
                    Text(
                        "Tap any app in the list and tick \"Include in daily schedule\" to add it.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        )
    }
}
