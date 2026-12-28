package com.example.captaincalc

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CaptainAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_SHOW_TEST_CARD = "com.example.captaincalc.SHOW_TEST_CARD"
    }

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var appBadgeView: TextView? = null
    private var rateTextView: TextView? = null
    private var detailsTextView: TextView? = null
    private var suggestTextView: TextView? = null
    private var cardBackground: GradientDrawable? = null

    private val handler = Handler(Looper.getMainLooper())
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private var lastOfferKey = ""
    private var lastRenderedSignature = ""
    private var cachedTripKm: Double? = null
    private var isScanningOcr = false
    private var lastOcrTimeMs = 0L
    private var ocrAttempts = 0
    private var pendingOcrRunnable: Runnable? = null

    private val plusCodeRegex = Pattern.compile("[A-Z0-9]{2,8}\\+[A-Z0-9]{2,5}", Pattern.CASE_INSENSITIVE)
    private val acceptPriceRegex = Pattern.compile(
        "(?:القبول\\s*مقابل|اقبل\\s*مقابل|accept\\s*for)[\\s|]*(\\d+(?:\\.\\d+)?)\\s*(?:ج\\.م|جنيه|EGP|LE)?",
        Pattern.CASE_INSENSITIVE
    )
    private val acceptPriceReversedRegex = Pattern.compile(
        "(\\d+(?:\\.\\d+)?)\\s*(?:ج\\.م|جنيه|EGP|LE)?[\\s|]*(?:القبول\\s*مقابل|اقبل\\s*مقابل|accept\\s*for)",
        Pattern.CASE_INSENSITIVE
    )
    private val dotSpaceRegex = Pattern.compile("(\\d)\\s*\\.\\s*(\\d)")
    private val decimalNumberRegex = Pattern.compile("(\\d+\\.\\d+)")
    private val intNumberRegex = Pattern.compile("(\\d+)")

    private val testReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_SHOW_TEST_CARD) {
                calculateAndDisplay("sinet.startup.inDriver", 120.0, 1.5, 10.0, statusMessage = null)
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
        val activeRoot = rootInActiveWindow
        val pkgName = event?.packageName?.toString()
            ?: activeRoot?.packageName?.toString()
            ?: return

        if (pkgName !in listOf("sinet.startup.inDriver", "com.didiglobal.driver", "com.ubercab.driver")) {
            return
        }

        val texts = LinkedHashSet<String>()
        var collectedFromWindows = false
        try {
            val allWindows = windows
            if (!allWindows.isNullOrEmpty()) {
                for (win in allWindows) {
                    val root = win.root ?: continue
                    if (root.packageName?.toString() == pkgName) {
                        collectTexts(root, texts)
                        collectedFromWindows = true
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (!collectedFromWindows && activeRoot != null) {
            collectTexts(activeRoot, texts)
        }

        if (texts.isEmpty()) return

        val fullScreenText = normalizeDigits(texts.joinToString(" | "))
        val price = extractPrice(fullScreenText) ?: return
        val rawDistances = extractDistancesKm(fullScreenText)
        val distances = if (pkgName == "sinet.startup.inDriver") rawDistances.distinct() else rawDistances
        if (distances.isEmpty()) return

        val prefsKey = getPrefsKey()

        if (distances.size >= 2) {
            val pickupKm = distances[0]
            val tripKm = distances[1]
            if (pickupKm + tripKm > 0.2) {
                cancelPendingOcr()
                val sig = "$pkgName-$price-$pickupKm-$tripKm-$prefsKey"
                if (sig != lastRenderedSignature) {
                    lastRenderedSignature = sig
                    calculateAndDisplay(pkgName, price, pickupKm, tripKm, statusMessage = null)
                }
            }
            return
        }

        val pickupKm = distances[0]
        val offerKey = "$pkgName-$price-$pickupKm"
        if (offerKey != lastOfferKey) {
            cancelPendingOcr()
            lastOfferKey = offerKey
            cachedTripKm = null
            ocrAttempts = 0
            lastRenderedSignature = ""
        }

        val knownTripKm = cachedTripKm
        if (knownTripKm != null) {
            val sig = "$offerKey-$knownTripKm-$prefsKey"
            if (sig != lastRenderedSignature) {
                lastRenderedSignature = sig
                calculateAndDisplay(pkgName, price, pickupKm, knownTripKm, statusMessage = null)
            }
            return
        }

        if (ocrAttempts == 0 && lastRenderedSignature != "$offerKey-scanning") {
            lastRenderedSignature = "$offerKey-scanning"
            val msg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "جاري قراءة مسافة الخريطة..."
            } else {
                "مسافة الوصول فقط (يتطلب أندرويد 11+)"
            }
            calculateAndDisplay(pkgName, price, pickupKm, null, statusMessage = msg)
        }

        if (pkgName == "sinet.startup.inDriver" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scheduleMapOcr(pkgName, price, pickupKm, offerKey)
        }
    }

    private fun scheduleMapOcr(pkgName: String, price: Double, pickupKm: Double, offerKey: String) {
        if (isScanningOcr || ocrAttempts >= 3 || cachedTripKm != null || pendingOcrRunnable != null) return

        val elapsed = System.currentTimeMillis() - lastOcrTimeMs
        val delayMs = max(350L, 1250L - elapsed)

        val runnable = Runnable {
            pendingOcrRunnable = null
            if (lastOfferKey != offerKey || cachedTripKm != null || isScanningOcr) return@Runnable

            isScanningOcr = true
            ocrAttempts++
            lastOcrTimeMs = System.currentTimeMillis()

            floatingView?.alpha = 0f
            handler.postDelayed({
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            ContextCompat.getMainExecutor(this),
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    floatingView?.alpha = 1f
                                    handleScreenshotResult(screenshot, pkgName, price, pickupKm, offerKey)
                                }

                                override fun onFailure(errorCode: Int) {
                                    floatingView?.alpha = 1f
                                    onOcrAttemptFinished(pkgName, price, pickupKm, offerKey, null)
                                }
                            }
                        )
                    } catch (_: Exception) {
                        floatingView?.alpha = 1f
                        onOcrAttemptFinished(pkgName, price, pickupKm, offerKey, null)
                    }
                } else {
                    floatingView?.alpha = 1f
                    isScanningOcr = false
                }
            }, 80L)
        }

        pendingOcrRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun handleScreenshotResult(
        screenshot: ScreenshotResult,
        pkgName: String,
        price: Double,
        pickupKm: Double,
        offerKey: String
    ) {
        var ocrBitmap: Bitmap? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val buffer = screenshot.hardwareBuffer
            try {
                val colorSpace = screenshot.colorSpace
                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                val softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                hwBitmap?.recycle()
                if (softBitmap != null) {
                    try {
                        val pillBox = findInDriveLimePill(softBitmap)
                        if (pillBox != null) {
                            ocrBitmap = prepareOcrBitmap(softBitmap, pillBox)
                        }
                    } finally {
                        softBitmap.recycle()
                    }
                }
            } catch (_: Exception) {
                ocrBitmap?.recycle()
                ocrBitmap = null
            } finally {
                buffer.close()
            }
        }

        val readyBitmap = ocrBitmap
        if (readyBitmap == null) {
            onOcrAttemptFinished(pkgName, price, pickupKm, offerKey, null)
            return
        }

        val image = InputImage.fromBitmap(readyBitmap, 0)
        textRecognizer.process(image)
            .addOnSuccessListener { visionText ->
                val tripKm = parseTripKmFromOcr(visionText)
                onOcrAttemptFinished(pkgName, price, pickupKm, offerKey, tripKm)
            }
            .addOnFailureListener {
                onOcrAttemptFinished(pkgName, price, pickupKm, offerKey, null)
            }
            .addOnCompleteListener {
                readyBitmap.recycle()
            }
    }

    private fun onOcrAttemptFinished(
        pkgName: String,
        price: Double,
        pickupKm: Double,
        offerKey: String,
        tripKm: Double?
    ) {
        isScanningOcr = false
        if (lastOfferKey != offerKey) return

        if (tripKm != null && tripKm in 0.2..200.0) {
            cachedTripKm = tripKm
            lastRenderedSignature = "$offerKey-$tripKm-${getPrefsKey()}"
            calculateAndDisplay(pkgName, price, pickupKm, tripKm, statusMessage = null)
        } else if (ocrAttempts < 3) {
            scheduleMapOcr(pkgName, price, pickupKm, offerKey)
        } else {
            lastRenderedSignature = "$offerKey-failed"
            calculateAndDisplay(
                pkgName,
                price,
                pickupKm,
                null,
                statusMessage = "تعذر قراءة الخريطة (وصول فقط)"
            )
        }
    }

    private fun findInDriveLimePill(bitmap: Bitmap): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        val yTop = (h * 0.06f).toInt()
        val yBot = (h * 0.58f).toInt()
        val scanH = yBot - yTop
        if (scanH <= 20 || w <= 20) return null

        val pixels = IntArray(w * scanH)
        bitmap.getPixels(pixels, 0, w, 0, yTop, w, scanH)

        val step = max(2, w / 180)
        val sh = (scanH + step - 1) / step
        val sw = (w + step - 1) / step
        val lime = BooleanArray(sh * sw)

        for (sy in 0 until sh) {
            val py = sy * step
            if (py >= scanH) continue
            val rowOffset = py * w
            val gridOffset = sy * sw
            for (sx in 0 until sw) {
                val px = sx * step
                if (px >= w) continue
                val c = pixels[rowOffset + px]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (r in 160..235 && g in 200..255 && b <= 115 && g >= r - 10 && (g - b) >= 110) {
                    lime[gridOffset + sx] = true
                }
            }
        }

        val maxGap = max(3, (w * 0.06f / step).roundToInt())
        val minRun = max(4, (w * 0.08f / step).roundToInt())
        val filled = BooleanArray(sh * sw)

        for (sy in 0 until sh) {
            val rowStart = sy * sw
            var runStart = -1
            var lastX = -1
            for (sx in 0 until sw) {
                if (lime[rowStart + sx]) {
                    if (runStart == -1) {
                        runStart = sx
                    } else if (sx - lastX > maxGap) {
                        if (lastX - runStart + 1 >= minRun) {
                            for (fx in runStart..lastX) filled[rowStart + fx] = true
                        }
                        runStart = sx
                    }
                    lastX = sx
                }
            }
            if (runStart != -1 && lastX - runStart + 1 >= minRun) {
                for (fx in runStart..lastX) filled[rowStart + fx] = true
            }
        }

        val visited = BooleanArray(sh * sw)
        val stack = IntArray(sh * sw)
        var bestArea = 0
        var bestBox: IntArray? = null

        for (sy in 0 until sh) {
            for (sx in 0 until sw) {
                val idx = sy * sw + sx
                if (!filled[idx] || visited[idx]) continue

                var sp = 0
                stack[sp++] = idx
                visited[idx] = true
                var minX = sx
                var maxX = sx
                var minY = sy
                var maxY = sy
                var area = 0

                while (sp > 0) {
                    val cur = stack[--sp]
                    val cy = cur / sw
                    val cx = cur % sw
                    area++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cy > 0) {
                        val n = cur - sw
                        if (filled[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                    if (cy + 1 < sh) {
                        val n = cur + sw
                        if (filled[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                    if (cx > 0) {
                        val n = cur - 1
                        if (filled[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                    if (cx + 1 < sw) {
                        val n = cur + 1
                        if (filled[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                }

                val x1 = minX * step
                val y1 = minY * step + yTop
                val x2 = min(w, (maxX + 1) * step)
                val y2 = min(h, (maxY + 1) * step + yTop)
                val bw = x2 - x1
                val bh = y2 - y1
                val bboxArea = max(1, (maxX - minX + 1) * (maxY - minY + 1))
                val fillRatio = area.toFloat() / bboxArea.toFloat()

                if (bw >= w * 0.10f && bw <= w * 0.45f &&
                    bh >= h * 0.035f && bh <= h * 0.15f &&
                    fillRatio >= 0.55f &&
                    area > bestArea
                ) {
                    bestArea = area
                    bestBox = intArrayOf(x1, y1, x2, y2)
                }
            }
        }
        return bestBox
    }

    private fun prepareOcrBitmap(source: Bitmap, box: IntArray): Bitmap? {
        val x1 = box[0]
        val y1 = box[1]
        val x2 = box[2]
        val y2 = box[3]
        val bw = x2 - x1
        val bh = y2 - y1
        if (bw <= 10 || bh <= 10) return null

        val insetX = max(2, (bw * 0.04f).toInt())
        val insetY = max(2, (bh * 0.09f).toInt())
        val cx1 = min(source.width - 1, max(0, x1 + insetX))
        val cy1 = min(source.height - 1, max(0, y1 + insetY))
        val cx2 = min(source.width, max(cx1 + 1, x2 - insetX))
        val cy2 = min(source.height, max(cy1 + 1, y2 - insetY))
        val cw = cx2 - cx1
        val ch = cy2 - cy1
        if (cw <= 8 || ch <= 8) return null

        val pixels = IntArray(cw * ch)
        source.getPixels(pixels, 0, cw, cx1, cy1, cw, ch)

        for (i in pixels.indices) {
            val c = pixels[i]
            val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            val v = (((lum - 80.0) / 75.0) * 255.0).roundToInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(v, v, v)
        }

        val grayBitmap = Bitmap.createBitmap(pixels, cw, ch, Bitmap.Config.ARGB_8888)
        val scale = (240 / ch).coerceIn(2, 4)
        val scaled = Bitmap.createScaledBitmap(grayBitmap, cw * scale, ch * scale, true)
        if (scaled !== grayBitmap) grayBitmap.recycle()

        val pad = 24
        val padded = Bitmap.createBitmap(scaled.width + pad * 2, scaled.height + pad * 2, Bitmap.Config.ARGB_8888)
        padded.eraseColor(Color.WHITE)
        Canvas(padded).drawBitmap(scaled, pad.toFloat(), pad.toFloat(), null)
        scaled.recycle()

        return padded
    }

    private fun parseTripKmFromOcr(visionText: Text): Double? {
        val lines = visionText.textBlocks
            .flatMap { it.lines }
            .sortedBy { it.boundingBox?.centerY() ?: 0 }

        if (lines.isEmpty()) return null

        for (line in lines.asReversed()) {
            val normalized = dotSpaceRegex.matcher(normalizeDigits(line.text)).replaceAll("$1.$2")
            val matcher = decimalNumberRegex.matcher(normalized)
            while (matcher.find()) {
                val value = matcher.group(1)?.toDoubleOrNull()
                if (value != null && value in 0.2..200.0) {
                    return value
                }
            }
        }

        val candidates = if (lines.size >= 2) lines.drop(1).asReversed() else lines.asReversed()
        for (line in candidates) {
            val normalized = normalizeDigits(line.text)
            val matcher = intNumberRegex.matcher(normalized)
            if (matcher.find()) {
                val value = matcher.group(1)?.toDoubleOrNull()
                if (value != null && value in 1.0..200.0) {
                    return value
                }
            }
        }
        return null
    }

    private fun cancelPendingOcr() {
        pendingOcrRunnable?.let { handler.removeCallbacks(it) }
        pendingOcrRunnable = null
    }

    private fun getPrefsKey(): String {
        val prefs = getSharedPreferences("captain_prefs", Context.MODE_PRIVATE)
        return "${prefs.getFloat("min_good_rate", 8.5f)}-${prefs.getFloat("fuel_per_km", 0f)}-${prefs.getFloat("comm_indrive", 10f)}-${prefs.getFloat("comm_didi", 15f)}-${prefs.getFloat("comm_uber", 20f)}"
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, list: MutableSet<String>) {
        if (node == null) return
        val txt = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (txt != null) list.add(txt)
        val desc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (desc != null && desc != txt) list.add(desc)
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
        listOf(acceptPriceRegex, acceptPriceReversedRegex).forEach { regex ->
            val matcher = regex.matcher(text)
            if (matcher.find()) {
                val acceptPrice = matcher.group(1)?.toDoubleOrNull()
                if (acceptPrice != null && acceptPrice in 5.0..5000.0) {
                    return acceptPrice
                }
            }
        }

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
        return prices.minOrNull()
    }

    private fun extractDistancesKm(text: String): List<Double> {
        val cleanText = plusCodeRegex.matcher(text).replaceAll(" ")

        val kmPattern = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:كم|كيلو|km)", Pattern.CASE_INSENSITIVE)
        val meterPattern = Pattern.compile(
            "(?:^|[\\s|(~])(\\d+(?:\\.\\d+)?)\\s*(?:متر|meters?)(?=$|[\\s|),،])|(?:^|[\\s|(~])(\\d+(?:\\.\\d+)?)\\s+(?:م|m)(?=$|[\\s|),،])",
            Pattern.CASE_INSENSITIVE
        )

        val distances = mutableListOf<Double>()

        val kmMatcher = kmPattern.matcher(cleanText)
        while (kmMatcher.find()) {
            kmMatcher.group(1)?.toDoubleOrNull()?.let {
                if (it in 0.1..250.0) distances.add(it)
            }
        }

        val mMatcher = meterPattern.matcher(cleanText)
        while (mMatcher.find()) {
            val raw = mMatcher.group(1) ?: mMatcher.group(2)
            raw?.toDoubleOrNull()?.let {
                if (it in 50.0..5000.0) distances.add(it / 1000.0)
            }
        }

        return distances
    }

    private fun calculateAndDisplay(
        pkgName: String,
        grossPrice: Double,
        pickupKm: Double,
        tripKm: Double?,
        statusMessage: String?
    ) {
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

        val commissionFactor = 1.0 - (commissionPercent / 100.0)
        val afterCommission = grossPrice * commissionFactor

        if (floatingView == null) {
            createFloatingCard()
        }

        if (tripKm == null) {
            cardBackground?.setColor(Color.parseColor("#D9820B"))
            appBadgeView?.text = appName
            rateTextView?.text = String.format(Locale.US, "السعر: %.0f ج", grossPrice)
            detailsTextView?.text = String.format(
                Locale.US,
                "بعد العمولة: %.0f ج | وصول: %.1f كم | %s",
                afterCommission,
                pickupKm,
                statusMessage ?: "جاري الحساب..."
            )
            suggestTextView?.visibility = View.GONE
            floatingView?.visibility = View.VISIBLE
            return
        }

        val totalKm = pickupKm + tripKm
        val netProfit = afterCommission - (totalKm * fuelPerKm)
        val netRatePerKm = netProfit / totalKm

        val bgColor = when {
            netRatePerKm >= minGoodRate -> Color.parseColor("#1B8A3D")
            netRatePerKm >= minGoodRate * 0.8 -> Color.parseColor("#D9820B")
            else -> Color.parseColor("#C62828")
        }

        cardBackground?.setColor(bgColor)
        appBadgeView?.text = appName
        rateTextView?.text = String.format(Locale.US, "%.1f ج / كم", netRatePerKm)
        detailsTextView?.text = String.format(
            Locale.US,
            "الصافي: %.0f ج | %.1f + %.1f = %.1f كم",
            netProfit,
            pickupKm,
            tripKm,
            totalKm
        )

        if (commissionFactor > 0.01) {
            val rawMinAsk = (totalKm * (minGoodRate + fuelPerKm)) / commissionFactor
            val minAskPrice = ceil(rawMinAsk - 1e-6).toInt().coerceAtLeast(1)
            val gap = ceil(minAskPrice - grossPrice - 1e-6).toInt()
            suggestTextView?.text = if (netRatePerKm >= minGoodRate) {
                "ممتاز ✓ | الحد الأدنى: $minAskPrice ج"
            } else if (gap > 0) {
                "اطلب على الأقل: $minAskPrice ج (+$gap ج)"
            } else {
                "اطلب على الأقل: $minAskPrice ج"
            }
            suggestTextView?.visibility = View.VISIBLE
        } else {
            suggestTextView?.visibility = View.GONE
        }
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
                cancelPendingOcr()
                floatingView?.visibility = View.GONE
                lastRenderedSignature = ""
                lastOfferKey = ""
                cachedTripKm = null
                ocrAttempts = 0
            }
        }

        detailsTextView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#F5F5F5"))
            setPadding(0, 8, 0, 0)
        }

        suggestTextView = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(18, 6, 18, 6)
            background = GradientDrawable().apply {
                cornerRadius = 14f
                setColor(Color.parseColor("#44000000"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 10
            }
            visibility = View.GONE
        }

        topRow.addView(appBadgeView)
        topRow.addView(rateTextView)
        topRow.addView(closeBtn)
        container.addView(topRow)
        container.addView(detailsTextView)
        container.addView(suggestTextView)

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
        cancelPendingOcr()
        try {
            unregisterReceiver(testReceiver)
        } catch (_: Exception) {
        }
        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }
        floatingView?.let { windowManager?.removeView(it) }
    }
}
