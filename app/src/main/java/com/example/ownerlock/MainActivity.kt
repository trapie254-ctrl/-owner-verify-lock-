package com.example.ownerlock

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

class OwnerAdminReceiver : DeviceAdminReceiver()

object OwnerSecurity {
    private const val PREFS = "owner_verify_prefs"

    fun sha256(input: String): String {
        val norm = input.trim().lowercase(Locale.ROOT)
        val bytes = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun saveQuestions(ctx: Context, q1: String, a1: String, q2: String, a2: String, q3: String, a3: String, pin: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("q1", q1.trim()).putString("a1", sha256(a1))
            .putString("q2", q2.trim()).putString("a2", sha256(a2))
            .putString("q3", q3.trim()).putString("a3", sha256(a3))
            .putString("pin", sha256(pin))
            .putBoolean("configured", true)
            .apply()
    }

    fun isConfigured(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("configured", false)
    fun setGuardEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("guard_on", on).apply()
    fun isGuardEnabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("guard_on", false)

    fun pickRandomQuestion(ctx: Context): Pair<Int, String> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val list = listOf(
            1 to (p.getString("q1", "Security Question 1") ?: "Security Question 1"),
            2 to (p.getString("q2", "Security Question 2") ?: "Security Question 2"),
            3 to (p.getString("q3", "Security Question 3") ?: "Security Question 3")
        )
        return list.random()
    }

    fun verifyAnswer(ctx: Context, index: Int, answer: String): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val expected = p.getString("a$index", "") ?: ""
        return expected.isNotEmpty() && sha256(answer) == expected
    }

    fun verifyPin(ctx: Context, pin: String): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val expected = p.getString("pin", "") ?: ""
        return expected.isNotEmpty() && sha256(pin) == expected
    }

    fun logFailedAttempt(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val count = p.getInt("fail_count", 0) + 1
        val time = SimpleDateFormat("dd MMM HH:mm:ss", Locale.getDefault()).format(Date())
        p.edit().putInt("fail_count", count).putString("last_fail", time).apply()
    }

    fun getIntruderSummary(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val count = p.getInt("fail_count", 0)
        val last = p.getString("last_fail", "None") ?: "None"
        return "Failed attempts: $count (Last: $last)"
    }
}

class OwnerGuardService : Service() {
    companion object {
        const val ACTION_START = "com.example.ownerlock.START"
        const val ACTION_LOCK_NOW = "com.example.ownerlock.LOCK_NOW"
        const val ACTION_STOP = "com.example.ownerlock.STOP"
        private const val CH_ID = "owner_guard_ch"
    }

    private lateinit var wm: WindowManager
    private var overlay: View? = null
    private var wrongAttempts = 0

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON && OwnerSecurity.isGuardEnabled(context)) {
                showGate()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CH_ID, "Owner Security Guard", NotificationManager.IMPORTANCE_LOW)
            )
        }
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                removeGate()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LOCK_NOW -> {
                startForeground(2001, buildNotif())
                showGate()
            }
            else -> startForeground(2001, buildNotif())
        }
        return START_STICKY
    }

    private fun showGate() {
        if (overlay != null || !Settings.canDrawOverlays(this)) return
        wrongAttempts = 0
        var (qIdx, qText) = OwnerSecurity.pickRandomQuestion(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F20F172A"))
            setPadding(64, 64, 64, 64)
        }
        val title = TextView(this).apply {
            text = "OWNER VERIFICATION"; textSize = 22f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#38BDF8"))
        }
        val tvQ = TextView(this).apply {
            text = qText; textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val tvErr = TextView(this).apply {
            text = "Answer your security question to unlock"; textSize = 13f; setTextColor(Color.parseColor("#94A3B8")); gravity = Gravity.CENTER
        }
        val etAns = EditText(this).apply {
            hint = "Your answer"; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val btnVerify = Button(this).apply {
            text = "Verify Owner"; setBackgroundColor(Color.parseColor("#059669")); setTextColor(Color.WHITE)
        }
        val etPin = EditText(this).apply {
            hint = "Master Recovery PIN"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
        }
        val btnPin = Button(this).apply {
            text = "Unlock with Recovery PIN"; setBackgroundColor(Color.parseColor("#334155")); setTextColor(Color.WHITE)
        }

        btnVerify.setOnClickListener {
            if (OwnerSecurity.verifyAnswer(this, qIdx, etAns.text.toString())) {
                removeGate()
            } else {
                wrongAttempts++
                OwnerSecurity.logFailedAttempt(this)
                etAns.setText("")
                if (wrongAttempts >= 3) {
                    ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200)
                    val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val comp = ComponentName(this, OwnerAdminReceiver::class.java)
                    if (dpm.isAdminActive(comp)) dpm.lockNow()
                    wrongAttempts = 0
                }
                val next = OwnerSecurity.pickRandomQuestion(this)
                qIdx = next.first; qText = next.second; tvQ.text = qText
                tvErr.text = "Wrong answer ($wrongAttempts/3). Try next question."
                tvErr.setTextColor(Color.parseColor("#F87171"))
            }
        }

        btnPin.setOnClickListener {
            if (OwnerSecurity.verifyPin(this, etPin.text.toString())) {
                removeGate()
            } else {
                tvErr.text = "Invalid Recovery PIN"; tvErr.setTextColor(Color.parseColor("#F87171"))
            }
        }

        root.addView(title); root.addView(tvQ); root.addView(tvErr)
        root.addView(etAns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 32; bottomMargin = 16 })
        root.addView(btnVerify, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 36 })
        root.addView(etPin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 12 })
        root.addView(btnPin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
        )
        overlay = root
        wm.addView(root, lp)
    }

    private fun removeGate() {
        overlay?.let { wm.removeView(it); overlay = null }
    }

    override fun onDestroy() {
        unregisterReceiver(screenReceiver)
        removeGate()
        super.onDestroy()
    }

    private fun buildNotif(): Notification = NotificationCompat.Builder(this, CH_ID)
        .setContentTitle("Owner Security Guard Active")
        .setContentText("Verifies owner on screen wake.")
        .setSmallIcon(android.R.drawable.ic_lock_lock)
        .setOngoing(true).build()
}

class MainActivity : AppCompatActivity() {
    private lateinit var tvStatus: TextView
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#F1F5F9")) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }

        val title = TextView(this).apply { text = "Owner Verify Lock"; textSize = 24f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#0F172A")) }
        tvStatus = TextView(this).apply { textSize = 13f; setTextColor(Color.parseColor("#475569")) }

        fun field(hint: String, secret: Boolean = false) = EditText(this).apply {
            this.hint = hint
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val q1 = field("Question 1 (e.g. First primary school?)"); val a1 = field("Answer 1", true)
        val q2 = field("Question 2 (e.g. Childhood nickname?)"); val a2 = field("Answer 2", true)
        val q3 = field("Question 3 (e.g. Secret phrase?)"); val a3 = field("Answer 3", true)
        val pin = field("Master Recovery PIN (4+ digits)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }

        val btnPerms = Button(this).apply { text = "1. Grant Overlay & Device Admin" }
        val btnSave = Button(this).apply { text = "2. Save Questions & Enable Guard"; setBackgroundColor(Color.parseColor("#059669")); setTextColor(Color.WHITE) }
        val btnTest = Button(this).apply { text = "3. Test Owner Lock Now"; setBackgroundColor(Color.parseColor("#0284C7")); setTextColor(Color.WHITE) }
        val btnOff = Button(this).apply { text = "Disable Guard"; setBackgroundColor(Color.parseColor("#DC2626")); setTextColor(Color.WHITE) }

        btnPerms.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            if (!Settings.canDrawOverlays(this)) startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            val comp = ComponentName(this, OwnerAdminReceiver::class.java)
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isAdminActive(comp)) {
                startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp))
            }
        }

        btnSave.setOnClickListener {
            if (q1.text.isBlank() || a1.text.isBlank() || q2.text.isBlank() || a2.text.isBlank() || q3.text.isBlank() || a3.text.isBlank() || pin.text.length < 4) {
                Toast.makeText(this, "Fill all 3 questions, answers, and a 4+ digit PIN", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            OwnerSecurity.saveQuestions(this, q1.text.toString(), a1.text.toString(), q2.text.toString(), a2.text.toString(), q3.text.toString(), a3.text.toString(), pin.text.toString())
            OwnerSecurity.setGuardEnabled(this, true)
            ContextCompat.startForegroundService(this, Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_START))
            updateStatus()
            Toast.makeText(this, "Owner Guard Enabled!", Toast.LENGTH_SHORT).show()
        }

        btnTest.setOnClickListener {
            if (!OwnerSecurity.isConfigured(this) || !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant permissions and save questions first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(this, Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_LOCK_NOW))
        }

        btnOff.setOnClickListener {
            OwnerSecurity.setGuardEnabled(this, false)
            startService(Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_STOP))
            updateStatus()
        }

        listOf(title, tvStatus, q1, a1, q2, a2, q3, a3, pin, btnPerms, btnSave, btnTest, btnOff).forEach { root.addView(it) }
        scroll.addView(root); setContentView(scroll)
        updateStatus()
    }

    override fun onResume() { super.onResume(); updateStatus() }

    private fun updateStatus() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = dpm.isAdminActive(ComponentName(this, OwnerAdminReceiver::class.java))
        tvStatus.text = "Overlay: ${Settings.canDrawOverlays(this)} | Device Admin: $admin | Guard: ${OwnerSecurity.isGuardEnabled(this)}\n${OwnerSecurity.getIntruderSummary(this)}"
    }
}
