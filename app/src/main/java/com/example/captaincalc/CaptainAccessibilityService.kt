package com.example.captaincalc

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.regex.Pattern

class CaptainAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_SHOW_TEST_CARD = "com.example.captaincalc.SHOW_TEST_CARD"
    }

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var appBadgeView: TextView? = null
    private var rateTextView: TextView? = null
    private var detailsTextView: TextView? = null
    private var cardBackground: GradientDrawable? = null
    private var lastSignature = ""

    private val testReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_SHOW_TEST_CARD) {
                // محاكاة رحلة تجريبية: 120 جنيه لمسافة إجمالية 11.5 كم على إندرايف
                calculateAndDisplay("sinet.startup.inDriver", 120.0, 11.5)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val filter = IntentFilter(ACTION_SHOW_TEST_CARD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(testReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(testReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val rootNode = rootInActiveWindow ?: return
        val pkgName = event?.packageName?.toString()
            ?: rootNode.packageName?.toString()
            ?: return

        val texts = mutableListOf<String>()
        collectTexts(rootNode, texts)
        if (texts.isEmpty()) return

        val fullScreenText = normalizeDigits(texts.joinToString(" | "))
        val price = extractPrice(fullScreenText)
        val totalKm = extractTotalDistanceKm(fullScreenText)

        if (price != null && totalKm != null && totalKm > 0.2) {
            val signature = "$pkgName-$price-$totalKm"
            if (signature != lastSignature) {
                lastSignature = signature
                calculateAndDisplay(pkgName, price, totalKm)
            }
        }
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, list: MutableList<String>) {
        if (node == null) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { list.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { list.add(it) }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), list)
        }
    }

    private fun normalizeDigits(input: String): String {
        val arabicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
        var result = input.replace("٫", ".").replace(",", ".")
        for (i in arabicDigits.indices) {
            result = result.replace(arabicDigits[i], ('0'.code + i).toChar())
        }
        return result
    }

    private fun extractPrice(text: String): Double? {
        val patterns = listOf(
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:ج\\.م|جنيه|EGP|LE)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:ج\\.م|EGP|LE)\\s*(\\d+(?:\\.\\d+)?)", Pattern.CASE_INSENSITIVE)
        )
        val prices = mutableListOf<Double>()
        for (pattern in patterns) {
            val matcher = pattern.matcher(text)
            while (matcher.find()) {
                matcher.group(1)?.toDoubleOrNull()?.let {
                    if (it in 5.0..5000.0) prices.add(it)
                }
            }
        }
        return prices.maxOrNull()
    }

    private fun extractTotalDistanceKm(text: String): Double? {
        val kmPattern = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:كم|كيلو|km)", Pattern.CASE_INSENSITIVE)
        val meterPattern = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:متر|م|m)(?!\\w)", Pattern.CASE_INSENSITIVE)

        val distances = mutableListOf<Double>()

        val kmMatcher = kmPattern.matcher(text)
        while (kmMatcher.find()) {
            kmMatcher.group(1)?.toDoubleOrNull()?.let {
                if (it in 0.1..250.0) distances.add(it)
            }
        }

        val mMatcher = meterPattern.matcher(text)
        while (mMatcher.find()) {
            mMatcher.group(1)?.toDoubleOrNull()?.let {
                if (it in 50.0..5000.0) distances.add(it / 1000.0)
            }
        }

        if (distances.isEmpty()) return null
        // جمع أول مسافتين (مسافة الوصول للعميل + مسافة التوصيل)
        return distances.take(2).sum()
    }

    private fun calculateAndDisplay(pkgName: String, grossPrice: Double, totalKm: Double) {
        if (!Settings.canDrawOverlays(this)) return

        val prefs = getSharedPreferences("captain_prefs", Context.MODE_PRIVATE)
        val minGoodRate = prefs.getFloat("min_good_rate", 8.5f).toDouble()
        val fuelPerKm = prefs.getFloat("fuel_per_km", 0f).toDouble()

        val (appName, commissionPercent) = when (pkgName) {
            "sinet.startup.inDriver" -> "inDrive" to prefs.getFloat("comm_indrive", 10f).toDouble()
            "com.didiglobal.driver" -> "DiDi" to prefs.getFloat("comm_didi", 15f).toDouble()
            "com.ubercab.driver" -> "Uber" to prefs.getFloat("comm_uber", 20f).toDouble()
            else -> "رحلة" to 0.0
        }

        val afterCommission = grossPrice * (1.0 - (commissionPercent / 100.0))
        val fuelCost = totalKm * fuelPerKm
        val netProfit = afterCommission - fuelCost
        val netRatePerKm = netProfit / totalKm

        showOrUpdateOverlay(appName, netRatePerKm, netProfit, totalKm, minGoodRate)
    }

    private fun showOrUpdateOverlay(
        appName: String,
        rate: Double,
        netProfit: Double,
        totalKm: Double,
        minGoodRate: Double
    ) {
        if (floatingView == null) {
            createFloatingCard()
        }

        val bgColor = when {
            rate >= minGoodRate -> Color.parseColor("#1B8A3D")       // أخضر: ممتاز
            rate >= minGoodRate * 0.8 -> Color.parseColor("#D9820B")  // برتقالي: مقبول
            else -> Color.parseColor("#C62828")                       // أحمر: غير مجزي
        }

        cardBackground?.setColor(bgColor)
        appBadgeView?.text = appName
        rateTextView?.text = String.format(Locale.US, "%.1f ج / كم", rate)
        detailsTextView?.text = String.format(
            Locale.US,
            "الصافي: %.0f ج | الإجمالي: %.1f كم",
            netProfit,
            totalKm
        )
        floatingView?.visibility = View.VISIBLE
    }

    private fun createFloatingCard() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 22, 36, 22)
            cardBackground = GradientDrawable().apply {
                cornerRadius = 32f
                setColor(Color.parseColor("#1B8A3D"))
            }
            background = cardBackground
            elevation = 12f
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        appBadgeView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(16, 4, 16, 4)
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#33000000"))
            }
        }

        rateTextView = TextView(this).apply {
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(20, 0, 24, 0)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(16, 4, 8, 4)
            setOnClickListener {
                floatingView?.visibility = View.GONE
                lastSignature = ""
            }
        }

        detailsTextView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#F5F5F5"))
            setPadding(0, 8, 0, 0)
        }

        topRow.addView(appBadgeView)
        topRow.addView(rateTextView)
        topRow.addView(closeBtn)
        container.addView(topRow)
        container.addView(detailsTextView)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 220
        }

        container.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        windowManager?.updateViewLayout(floatingView, params)
                        return true
                    }
                }
                return false
            }
        })

        floatingView = container
        windowManager?.addView(floatingView, params)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(testReceiver)
        } catch (_: Exception) {
        }
        floatingView?.let { windowManager?.removeView(it) }
    }
}
