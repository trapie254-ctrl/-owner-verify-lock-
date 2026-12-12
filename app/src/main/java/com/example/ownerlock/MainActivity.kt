package com.example.ownerlock

import android.Manifest
import android.animation.ObjectAnimator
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
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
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
        return listOf(
            1 to (p.getString("q1", "Security Question 1") ?: "Security Question 1"),
            2 to (p.getString("q2", "Security Question 2") ?: "Security Question 2"),
            3 to (p.getString("q3", "Security Question 3") ?: "Security Question 3")
        ).random()
    }

    fun verifyAnswer(ctx: Context, index: Int, answer: String): Boolean {
        val expected = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("a$index", "") ?: ""
        return expected.isNotEmpty() && sha256(answer) == expected
    }

    fun verifyPin(ctx: Context, pin: String): Boolean {
        val expected = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("pin", "") ?: ""
        return expected.isNotEmpty() && sha256(pin) == expected
    }

    fun logFailedAttempt(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val count = p.getInt("fail_count", 0) + 1
        val time = SimpleDateFormat("dd MMM HH:mm:ss", Locale.getDefault()).format(Date())
        p.edit().putInt("fail_count", count).putString("last_fail", time).apply()
    }

    fun getFailCount(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("fail_count", 0)
    fun getLastFail(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last_fail", "None") ?: "None"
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
            if (intent.action == Intent.ACTION_SCREEN_ON && OwnerSecurity.isGuardEnabled(context)) showGate()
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
            ACTION_STOP -> { removeGate(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
            ACTION_LOCK_NOW -> { startForeground(2001, buildNotif()); showGate() }
            else -> startForeground(2001, buildNotif())
        }
        return START_STICKY
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun showGate() {
        if (overlay != null || !Settings.canDrawOverlays(this)) return
        wrongAttempts = 0
        var (qIdx, qText) = OwnerSecurity.pickRandomQuestion(this)

        val backdrop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#F5090D16"), Color.parseColor("#F51E1B4B")))
        }

        val vaultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(22), dp(24), dp(22), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111827")); setStroke(dp(2), Color.parseColor("#06B6D4")); cornerRadius = dp(24).toFloat()
            }
        }

        val badge = TextView(this).apply {
            text = "SECURITY VAULT"; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#22D3EE"))
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { setColor(Color.parseColor("#083344")); cornerRadius = dp(50).toFloat() }
        }
        val tvQ = TextView(this).apply {
            text = qText; textSize = 19f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val tvDots = TextView(this).apply {
            text = "○  ○  ○"; textSize = 16f; setTextColor(Color.parseColor("#38BDF8")); gravity = Gravity.CENTER
        }
        val tvErr = TextView(this).apply {
            text = "Verify you are the real owner"; textSize = 13f; setTextColor(Color.parseColor("#94A3B8")); gravity = Gravity.CENTER
        }

        fun darkInput(hint: String, isPin: Boolean = false) = EditText(this).apply {
            this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (isPin) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); setStroke(dp(1), Color.parseColor("#334155")); cornerRadius = dp(12).toFloat() }
        }

        val etAns = darkInput("Type your secret answer")
        val btnVerify = Button(this).apply {
            text = "Unlock Phone"; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor("#059669"), Color.parseColor("#0D9488"))).apply { cornerRadius = dp(12).toFloat() }
        }
        val etPin = darkInput("Master Recovery PIN", true)
        val btnPin = Button(this).apply {
            text = "Use Recovery PIN"; setTextColor(Color.parseColor("#CBD5E1"))
            background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); setStroke(dp(1), Color.parseColor("#475569")); cornerRadius = dp(12).toFloat() }
        }

        btnVerify.setOnClickListener {
            if (OwnerSecurity.verifyAnswer(this, qIdx, etAns.text.toString())) {
                removeGate()
            } else {
                wrongAttempts++
                OwnerSecurity.logFailedAttempt(this)
                etAns.setText("")
                ObjectAnimator.ofFloat(vaultCard, "translationX", 0f, -22f, 22f, -14f, 14f, -6f, 6f, 0f).setDuration(420L).start()
                if (wrongAttempts >= 3) {
                    ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200)
                    val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val comp = ComponentName(this, OwnerAdminReceiver::class.java)
                    if (dpm.isAdminActive(comp)) dpm.lockNow()
                    wrongAttempts = 0
                }
                tvDots.text = when (wrongAttempts) { 1 -> "●  ○  ○"; 2 -> "●  ●  ○"; else -> "○  ○  ○" }
                tvDots.setTextColor(Color.parseColor("#F43F5E"))
                val next = OwnerSecurity.pickRandomQuestion(this)
                qIdx = next.first; qText = next.second; tvQ.text = qText
                tvErr.text = "Wrong answer ($wrongAttempts/3) — try next question"; tvErr.setTextColor(Color.parseColor("#FB7185"))
            }
        }

        btnPin.setOnClickListener {
            if (OwnerSecurity.verifyPin(this, etPin.text.toString())) removeGate()
            else {
                ObjectAnimator.ofFloat(vaultCard, "translationX", 0f, -18f, 18f, -10f, 10f, 0f).setDuration(350L).start()
                tvErr.text = "Invalid Recovery PIN"; tvErr.setTextColor(Color.parseColor("#FB7185"))
            }
        }

        vaultCard.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
        vaultCard.addView(tvQ, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        vaultCard.addView(tvDots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        vaultCard.addView(tvErr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(18) })
        vaultCard.addView(etAns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })
        vaultCard.addView(btnVerify, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(20) })
        vaultCard.addView(etPin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        vaultCard.addView(btnPin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))

        backdrop.addView(vaultCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        vaultCard.alpha = 0f; vaultCard.translationY = 60f
        vaultCard.animate().alpha(1f).translationY(0f).setDuration(350L).setInterpolator(DecelerateInterpolator()).start()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
        )
        overlay = backdrop
        wm.addView(backdrop, lp)
    }

    private fun removeGate() { overlay?.let { wm.removeView(it); overlay = null } }
    override fun onDestroy() { unregisterReceiver(screenReceiver); removeGate(); super.onDestroy() }

    private fun buildNotif(): Notification = NotificationCompat.Builder(this, CH_ID)
        .setContentTitle("Owner Security Guard Active").setContentText("Verifies owner on screen wake.")
        .setSmallIcon(android.R.drawable.ic_lock_lock).setOngoing(true).build()
}

class MainActivity : AppCompatActivity() {
    private lateinit var tvGuardPill: TextView
    private lateinit var tvIntruderPill: TextView
    private lateinit var tvPerms: TextView
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun box(bg: String, border: String, r: Int = 16) = GradientDrawable().apply {
        setColor(Color.parseColor(bg)); setStroke(dp(1), Color.parseColor(border)); cornerRadius = dp(r).toFloat()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = FrameLayout(this)
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B1120")) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(18), dp(16), dp(24)) }
        val animatedCards = mutableListOf<View>()

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor("#1E1B4B"), Color.parseColor("#312E81"), Color.parseColor("#0E7490"))).apply { cornerRadius = dp(20).toFloat() }
        }
        hero.addView(TextView(this).apply { text = "OWNER VERIFY LOCK"; textSize = 21f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE) })
        hero.addView(TextView(this).apply { text = "Deep question-based shield + intruder alarm"; textSize = 12f; setTextColor(Color.parseColor("#BAE6FD")) })

        val pills = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tvGuardPill = TextView(this).apply { textSize = 11f; setTypeface(null, Typeface.BOLD); setPadding(dp(10), dp(5), dp(10), dp(5)) }
        tvIntruderPill = TextView(this).apply { textSize = 11f; setTypeface(null, Typeface.BOLD); setPadding(dp(10), dp(5), dp(10), dp(5)) }
        pills.addView(tvGuardPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        pills.addView(tvIntruderPill)
        hero.addView(pills, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        tvPerms = TextView(this).apply { textSize = 11f; setTextColor(Color.parseColor("#CBD5E1")) }
        hero.addView(tvPerms, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
        animatedCards.add(hero)

        fun darkField(hint: String, secret: Boolean = false) = EditText(this).apply {
            this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#64748B")); textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = box("#0F172A", "#334155", 10)
        }

        fun questionCard(label: String, qHint: String, aHint: String): Pair<EditText, EditText> {
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box("#1E293B", "#334155"); setPadding(dp(14), dp(12), dp(14), dp(12)) }
            c.addView(TextView(this).apply { text = label; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#38BDF8")) })
            val q = darkField(qHint); val a = darkField(aHint, true)
            c.addView(q, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(8) })
            c.addView(a)
            root.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
            animatedCards.add(c)
            return q to a
        }

        val (q1, a1) = questionCard("SECURITY QUESTION 1", "e.g. First primary school?", "Secret answer 1")
        val (q2, a2) = questionCard("SECURITY QUESTION 2", "e.g. Childhood nickname?", "Secret answer 2")
        val (q3, a3) = questionCard("SECURITY QUESTION 3", "e.g. Secret passphrase?", "Secret answer 3")

        val pinCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box("#1E293B", "#334155"); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        pinCard.addView(TextView(this).apply { text = "MASTER RECOVERY PIN"; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#FBBF24")) })
        val pin = darkField("4+ digit backup PIN", true).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        pinCard.addView(pin, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(pinCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
        animatedCards.add(pinCard)

        fun actionBtn(label: String, c1: String, c2: String, onClick: () -> Unit) = Button(this).apply {
            text = label; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor(c1), Color.parseColor(c2))).apply { cornerRadius = dp(14).toFloat() }
            setOnClickListener { v ->
                v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80L).withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(100L).start() }.start()
                onClick()
            }
            root.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(10) })
        }

        actionBtn("1. Grant Overlay & Device Admin", "#4F46E5", "#6366F1") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            if (!Settings.canDrawOverlays(this)) startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            val comp = ComponentName(this, OwnerAdminReceiver::class.java)
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (!dpm.isAdminActive(comp)) startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp))
        }

        actionBtn("2. Save Questions & Activate Guard", "#059669", "#0D9488") {
            if (q1.text.isBlank() || a1.text.isBlank() || q2.text.isBlank() || a2.text.isBlank() || q3.text.isBlank() || a3.text.isBlank() || pin.text.length < 4) {
                Toast.makeText(this, "Fill all 3 questions, answers, and a 4+ digit PIN", Toast.LENGTH_LONG).show(); return@actionBtn
            }
            OwnerSecurity.saveQuestions(this, q1.text.toString(), a1.text.toString(), q2.text.toString(), a2.text.toString(), q3.text.toString(), a3.text.toString(), pin.text.toString())
            OwnerSecurity.setGuardEnabled(this, true)
            ContextCompat.startForegroundService(this, Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_START))
            updateStatus()
            Toast.makeText(this, "Owner Vault Activated!", Toast.LENGTH_SHORT).show()
        }

        actionBtn("3. Test Owner Lock Now", "#0284C7", "#06B6D4") {
            if (!OwnerSecurity.isConfigured(this) || !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant permissions and save questions first", Toast.LENGTH_SHORT).show(); return@actionBtn
            }
            ContextCompat.startForegroundService(this, Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_LOCK_NOW))
        }

        actionBtn("Disable Guard", "#BE123C", "#E11D48") {
            OwnerSecurity.setGuardEnabled(this, false)
            startService(Intent(this, OwnerGuardService::class.java).setAction(OwnerGuardService.ACTION_STOP))
            updateStatus()
        }

        scroll.addView(root)
        container.addView(scroll)

        // Opening Splash Animation Overlay
        val splash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#090D16"), Color.parseColor("#1E1B4B")))
        }
        val emblem = TextView(this).apply {
            text = "OV"; textSize = 30f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#22D3EE")); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#083344")); setStroke(dp(3), Color.parseColor("#06B6D4")) }
            scaleX = 0.3f; scaleY = 0.3f; alpha = 0f
        }
        val splashTitle = TextView(this).apply {
            text = "OWNER VERIFY LOCK"; textSize = 22f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
            alpha = 0f; translationY = 40f
        }
        val splashSub = TextView(this).apply {
            text = "Initializing Security Vault..."; textSize = 13f; setTextColor(Color.parseColor("#38BDF8"))
            alpha = 0f
        }
        splash.addView(emblem, LinearLayout.LayoutParams(dp(92), dp(92)).apply { bottomMargin = dp(18) })
        splash.addView(splashTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        splash.addView(splashSub)
        container.addView(splash, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(container)
        updateStatus()

        animatedCards.forEach { it.alpha = 0f; it.translationY = 40f }
        emblem.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(500L).setInterpolator(OvershootInterpolator(1.5f)).start()
        splashTitle.animate().alpha(1f).translationY(0f).setDuration(420L).setStartDelay(180L).setInterpolator(DecelerateInterpolator()).start()
        splashSub.animate().alpha(1f).setDuration(350L).setStartDelay(320L).start()

        splash.animate().alpha(0f).setDuration(350L).setStartDelay(950L).withEndAction {
            container.removeView(splash)
            animatedCards.forEachIndexed { idx, v ->
                v.animate().alpha(1f).translationY(0f).setDuration(340L).setStartDelay(idx * 60L).setInterpolator(DecelerateInterpolator()).start()
            }
        }.start()
    }

    override fun onResume() { super.onResume(); updateStatus() }

    private fun updateStatus() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = dpm.isAdminActive(ComponentName(this, OwnerAdminReceiver::class.java))
        val guardOn = OwnerSecurity.isGuardEnabled(this)
        val fails = OwnerSecurity.getFailCount(this)

        tvGuardPill.text = if (guardOn) "● GUARD ACTIVE" else "● GUARD PAUSED"
        tvGuardPill.setTextColor(Color.parseColor(if (guardOn) "#6EE7B7" else "#FDE68A"))
        tvGuardPill.background = GradientDrawable().apply { setColor(Color.parseColor(if (guardOn) "#064E3B" else "#78350F")); cornerRadius = dp(50).toFloat() }

        tvIntruderPill.text = "$fails Failed (Last: ${OwnerSecurity.getLastFail(this)})"
        tvIntruderPill.setTextColor(Color.parseColor(if (fails > 0) "#FDA4AF" else "#BAE6FD"))
        tvIntruderPill.background = GradientDrawable().apply { setColor(Color.parseColor(if (fails > 0) "#881337" else "#0C4A6E")); cornerRadius = dp(50).toFloat() }

        tvPerms.text = "Overlay: ${if (Settings.canDrawOverlays(this)) "Ready" else "Needed"}   •   Device Admin: ${if (admin) "Ready" else "Needed"}"
    }
}
