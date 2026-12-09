package com.maxx.tmdb

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure Kotlin / Android Canvas port of `workers.txt` (`bp-cs3` Poster API).
 * Performs poster & logo selection, luminance/palette analysis, smooth bottom gradient fade,
 * transparent PNG logo placement (with contrast-aware white/dark/halo tinting), wrapped title fallback,
 * genre/rating + language lines, and glossy top badge compositing directly on-device into WebP.
 */
object PosterRenderer {

    private val OFF_VALUES = setOf("0", "off", "false", "no", "none", "hide")

    data class PaletteAnalysis(
        val fade: Int,
        val fadeL: Int,
        val fadeR: Int,
        val fadeLum: Double,
        val badgeA: Int,
        val badgeB: Int,
        val badgeAlpha: Int,
        val fadeLight: Int,
        val fadeLightL: Int,
        val fadeLightR: Int,
        val fadeLightLum: Double,
        val ink: Int,
        val badgeLA: Int,
        val badgeLB: Int,
        val badgeLight: Boolean,
        val textColor: Int,
        val midLum: Double,
        val midWhite: Double,
        val topLum: Double,
        val botLum: Double,
        val avgLum: Double
    ) {
        fun isBrightMid(): Boolean = midLum > 0.45 || midWhite > 0.25
    }

    data class SelectedArtwork(
        val posterPath: String,
        val logoPath: String? = null,
        val logoWidth: Int = 500,
        val logoHeight: Int = 200,
        val bakedText: Boolean = false
    )

    private val DEFAULT_PALETTE by lazy {
        PaletteAnalysis(
            fade = 0xFF0A0A10.toInt(),
            fadeL = 0xFF0A0A10.toInt(),
            fadeR = 0xFF0A0A10.toInt(),
            fadeLum = 0.004,
            badgeA = 0xFF33415F.toInt(),
            badgeB = 0xFF222C44.toInt(),
            badgeAlpha = (0.72 * 255).roundToInt(),
            fadeLight = 0xFFEEEFF3.toInt(),
            fadeLightL = 0xFFEEEFF3.toInt(),
            fadeLightR = 0xFFEEEFF3.toInt(),
            fadeLightLum = 0.86,
            ink = 0xFF1B1D26.toInt(),
            badgeLA = 0xFFF1F2F6.toInt(),
            badgeLB = 0xFFDCDFE8.toInt(),
            badgeLight = false,
            textColor = 0xFFD4D8E4.toInt(),
            midLum = 0.0,
            midWhite = 0.0,
            topLum = 0.1,
            botLum = 0.05,
            avgLum = 0.1
        )
    }

    /** Exact rule cascade from `workers.txt` (lines 696-757) selecting best logo PNG + poster artwork. */
    fun selectArtwork(
        images: TmdbImages?,
        defaultPosterPath: String?,
        logoLang: String,
        fallbackLang: String = "en",
        forcedPosterPath: String? = null
    ): SelectedArtwork? {
        val code = if (logoLang in OFF_VALUES) "none" else SharedTmdbClient.toIso6391(logoLang)
        val fb = SharedTmdbClient.toIso6391(fallbackLang)
        val allPosters = images?.posters.orEmpty()
        val byVoteDesc = compareByDescending<TmdbImageFile> { it.voteAverage ?: 0.0 }
            .thenByDescending { it.voteCount ?: 0 }

        fun postersIn(lang: String?): List<TmdbImageFile> =
            allPosters.filter { it.iso6391 == lang && !it.filePath.isNullOrBlank() }.sortedWith(byVoteDesc)

        val pngLogos = images?.logos.orEmpty()
            .filter { !it.filePath.isNullOrBlank() && it.filePath.endsWith(".png", ignoreCase = true) }

        fun logosIn(lang: String?): List<TmdbImageFile> =
            pngLogos.filter { it.iso6391 == lang }.sortedWith(
                compareByDescending<TmdbImageFile> { it.voteAverage ?: 0.0 }
                    .thenByDescending { it.voteCount ?: 0 }
                    .thenByDescending { it.width ?: 0 }
            )

        var chosenLogo: TmdbImageFile? = null
        var posterCandidates: List<TmdbImageFile> = emptyList()
        var listBaked = false

        if (code != "none") {
            val ownLogos = logosIn(code)
            if (ownLogos.isNotEmpty()) {
                chosenLogo = ownLogos.first()
            } else if (forcedPosterPath.isNullOrBlank() && postersIn(code).isNotEmpty()) {
                posterCandidates = postersIn(code)
                listBaked = true
            } else {
                val altLogos = logosIn(fb).ifEmpty { logosIn(null) }
                if (altLogos.isNotEmpty()) chosenLogo = altLogos.first()
            }
        }

        if (forcedPosterPath.isNullOrBlank() && posterCandidates.isEmpty()) {
            var textless = postersIn(null)
            if (code != "none" && chosenLogo == null) {
                val titled = postersIn(fb)
                    .ifEmpty { postersIn("en") }
                    .ifEmpty { allPosters.filter { it.iso6391 != null && !it.filePath.isNullOrBlank() }.sortedWith(byVoteDesc) }
                if (titled.isNotEmpty()) {
                    textless = titled
                    listBaked = true
                }
            } else {
                if (textless.isEmpty()) {
                    textless = postersIn("en")
                    listBaked = textless.isNotEmpty()
                }
                if (textless.isEmpty()) {
                    textless = allPosters.filter { !it.filePath.isNullOrBlank() }.sortedWith(byVoteDesc)
                    listBaked = textless.isNotEmpty()
                }
            }
            posterCandidates = textless
        }

        val resolvedPoster = forcedPosterPath?.takeIf { it.isNotBlank() }
            ?: posterCandidates.firstOrNull()?.filePath
            ?: defaultPosterPath?.takeIf { it.isNotBlank() }
            ?: return null

        return SelectedArtwork(
            posterPath = resolvedPoster,
            logoPath = chosenLogo?.filePath,
            logoWidth = chosenLogo?.width ?: 500,
            logoHeight = chosenLogo?.height ?: 200,
            bakedText = listBaked
        )
    }

    /** Compute top badge text using TMDB release date, status, and daily trending rank (`workers.txt` `autoTop`). */
    fun autoTopBadge(
        isTv: Boolean,
        releaseDate: String?,
        lastAirDate: String?,
        status: String?,
        showType: String?,
        trendingRank: Int = 0
    ): String {
        val nowMs = System.currentTimeMillis()
        val dayMs = 86_400_000L
        val parser = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val monFmt = SimpleDateFormat("MMM d", Locale.US)
        val fullFmt = SimpleDateFormat("MMM d, yyyy", Locale.US)
        val curYear = SimpleDateFormat("yyyy", Locale.US).format(Date(nowMs))

        val rel = releaseDate?.take(10)?.let { runCatching { parser.parse(it) }.getOrNull() }
        val last = if (isTv) lastAirDate?.take(10)?.let { runCatching { parser.parse(it) }.getOrNull() } else null

        if (rel != null && rel.time > nowMs) {
            val formatted = if (releaseDate.startsWith(curYear)) monFmt.format(rel) else fullFmt.format(rel)
            return "Coming $formatted"
        }
        if (rel == null && status in setOf("Planned", "In Production", "Post Production", "Pilot")) {
            return "Coming Soon"
        }
        if (trendingRank > 0) return "#$trendingRank Today"
        if (rel != null && nowMs - rel.time <= 30L * dayMs) return "Just Added"
        if (isTv) {
            if (status == "Returning Series" && last != null && nowMs - last.time <= 14L * dayMs) return "New Episode"
            if (showType == "Miniseries") return "Limited Series"
            if (status == "Returning Series") return "Ongoing"
        }
        return ""
    }

    /** Analyze poster bitmap colors, luminance, badge gradient tones, and bottom hue fade (`workers.txt` lines 359-435). */
    fun analyzePoster(bmp: Bitmap): PaletteAnalysis {
        return try {
            val w = 16
            val h = 24
            val small = Bitmap.createScaledBitmap(bmp, w, h, true)
            val pixels = IntArray(w * h)
            small.getPixels(pixels, 0, w, 0, 0, w, h)
            if (small !== bmp) small.recycle()

            fun sliceRows(y0: Int, y1: Int, x0: Int = 0, x1: Int = w): List<IntArray> {
                val out = ArrayList<IntArray>()
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val px = pixels[y * w + x]
                        out.add(intArrayOf(Color.red(px), Color.green(px), Color.blue(px)))
                    }
                }
                return out
            }

            val third = max(1, (w / 3.0).roundToInt())
            val y72 = (h * 0.72).roundToInt()
            val cx0 = (w * 0.25).roundToInt()
            val cx1 = max(cx0 + 1, (w * 0.75).roundToInt())

            val topC = avgRgb(sliceRows(0, max(1, (h * 0.15).roundToInt()), cx0, cx1))
            val bot = avgRgb(sliceRows(y72, h))
            val botL = avgRgb(sliceRows(y72, h, 0, third))
            val botR = avgRgb(sliceRows(y72, h, w - third, w))
            val midCells = sliceRows((h * 0.35).roundToInt(), (h * 0.7).roundToInt())
            val mid = avgRgb(midCells)
            val midWhite = if (midCells.isEmpty()) 0.0 else midCells.count { relLum(it) > 0.6 }.toDouble() / midCells.size

            var ac0 = 0.0
            var ac1 = 0.0
            var ac2 = 0.0
            var ws = 0.0
            val bins = DoubleArray(12)
            val binS = DoubleArray(12)
            val allRgbs = ArrayList<IntArray>(pixels.size)

            for (px in pixels) {
                val c = intArrayOf(Color.red(px), Color.green(px), Color.blue(px))
                allRgbs.add(c)
                val hsl = rgb2hsl(c)
                val s = hsl[1]
                val l = hsl[2]
                if (s > 0.35 && l > 0.2 && l < 0.75) {
                    ac0 += c[0] * s
                    ac1 += c[1] * s
                    ac2 += c[2] * s
                    ws += s
                }
                val wgt = s * (1.0 - abs(2.0 * l - 1.0))
                if (wgt > 0.02) {
                    val k = min(11, floor(hsl[0] * 12.0).toInt().coerceAtLeast(0))
                    bins[k] += wgt
                    binS[k] += s * wgt
                }
            }
            val accent = if (ws > 0.0) intArrayOf((ac0 / ws).roundToInt(), (ac1 / ws).roundToInt(), (ac2 / ws).roundToInt()) else topC

            var bi = 0
            for (k in 1 until 12) if (bins[k] > bins[bi]) bi = k
            val useDom = pixels.isNotEmpty() && (bins[bi] / pixels.size) > 0.06
            val domH = (bi + 0.5) / 12.0
            val domS = if (bins[bi] > 0.0) binS[bi] / bins[bi] else 0.0

            val topLum = relLum(topC)
            val brightTop = topLum > 0.4
            val base = if (rgb2hsl(topC)[1] > 0.12) topC else accent

            val fC = fadeRgb(bot, useDom, domH, domS)
            val fL = mixRgb(fadeRgb(botL, useDom, domH, domS), fC, 0.35)
            val fR = mixRgb(fadeRgb(botR, useDom, domH, domS), fC, 0.35)

            val botHsl = rgb2hsl(bot)
            val lC = lightTone(bot)
            val lL = mixRgb(lightTone(botL), lC, 0.35)
            val lR = mixRgb(lightTone(botR), lC, 0.35)
            val ink = hsl2rgb(doubleArrayOf(botHsl[0], min(0.45, botHsl[1] * 0.8 + 0.1), 0.14))

            val (bA, bB) = badgeTones(base, brightTop)
            val (blA, blB) = badgeLightTones(base)
            val fHsl = rgb2hsl(fC)

            PaletteAnalysis(
                fade = toColorInt(fC),
                fadeL = toColorInt(fL),
                fadeR = toColorInt(fR),
                fadeLum = relLum(fC),
                badgeA = toColorInt(bA),
                badgeB = toColorInt(bB),
                badgeAlpha = ((if (topLum > 0.45) 0.9 else if (brightTop) 0.86 else 0.72) * 255).roundToInt(),
                fadeLight = toColorInt(lC),
                fadeLightL = toColorInt(lL),
                fadeLightR = toColorInt(lR),
                fadeLightLum = relLum(lC),
                ink = toColorInt(ink),
                badgeLA = toColorInt(blA),
                badgeLB = toColorInt(blB),
                badgeLight = topLum > 0.45,
                textColor = toColorInt(hsl2rgb(doubleArrayOf(fHsl[0], 0.25, 0.88))),
                midLum = relLum(mid),
                midWhite = midWhite,
                topLum = topLum,
                botLum = relLum(bot),
                avgLum = relLum(avgRgb(allRgbs))
            )
        } catch (_: Throwable) {
            DEFAULT_PALETTE
        }
    }

    /** Compute alpha-weighted brightness of transparent logo bitmap (`workers.txt` `analyzeLogo`). */
    fun analyzeLogoLum(bmp: Bitmap): Double {
        return try {
            val small = Bitmap.createScaledBitmap(bmp, 24, 24, true)
            val px = IntArray(24 * 24)
            small.getPixels(px, 0, 24, 0, 0, 24, 24)
            if (small !== bmp) small.recycle()
            var sum = 0.0
            var count = 0
            for (c in px) {
                if (Color.alpha(c) > 128) {
                    sum += relLum(intArrayOf(Color.red(c), Color.green(c), Color.blue(c)))
                    count++
                }
            }
            if (count > 0) sum / count else 1.0
        } catch (_: Throwable) {
            1.0
        }
    }

    /** Render complete `workers.txt`-style composited poster directly to compressed WebP bytes. */
    fun renderTmdbPoster(
        posterBytes: ByteArray,
        logoBytes: ByteArray?,
        artwork: SelectedArtwork,
        title: String,
        genreLine: String?,
        rating: Double?,
        voteCount: Int,
        displayLanguage: String?,
        topBadge: String?,
        targetW: Int = 360
    ): ByteArray? {
        val posterBmp = BitmapFactory.decodeByteArray(posterBytes, 0, posterBytes.size) ?: return null
        val logoBmp = logoBytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
        try {
            val w = targetW.coerceIn(180, 750)
            val h = (w * 1.5f).roundToInt()
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val pal = analyzePoster(posterBmp)

            val showPosterTitle = artwork.bakedText && logoBmp == null
            val zoom = if (artwork.bakedText && logoBmp != null) 1.2f else 1.0f

            // 1. Background poster (`xMidYMid slice` with optional top zoom crop)
            drawPosterSlice(canvas, posterBmp, w, h, zoom)

            // 2. Quintic smootherstep gradient fade at bottom
            val light = pal.botLum > 0.45
            val fs = when {
                showPosterTitle -> 0.84f
                pal.isBrightMid() -> 0.30f
                pal.avgLum > 0.28 -> 0.42f
                else -> 0.50f
            }
            val fadeY = (h * fs).roundToInt().toFloat()
            val baseColor = if (light) pal.fadeLight else pal.fade
            drawSmoothFade(canvas, w.toFloat(), fadeY, h.toFloat(), baseColor)

            // 3. Layout geometry matching workers.txt (`bottom` pos)
            val tSize = (w * 0.056f).roundToInt().toFloat()
            val lSize = max(10f, (tSize * 0.74f))
            val gapPx = tSize * 0.95f

            val langText = displayLanguage?.trim()?.takeIf { it.isNotBlank() }?.uppercase(Locale.US).orEmpty()
            val bottomLine = buildString {
                if (!genreLine.isNullOrBlank()) append(genreLine)
                if (rating != null && rating > 0.0 && voteCount > 0) {
                    if (isNotEmpty()) append(" • ")
                    append("★ ").append(String.format(Locale.US, "%.1f", rating))
                }
            }.let { raw -> if (showPosterTitle) raw else raw }

            val anchorA = h * 0.95f
            val langBase = anchorA
            val langCapTop = langBase - lSize * 0.72f
            var textBase = anchorA - h * 0.024f
            if (langText.isNotEmpty()) {
                textBase = min(textBase, langCapTop - lSize * 1.15f)
            }
            val textTop = textBase - tSize * 0.75f
            var logoBottom = when {
                bottomLine.isNotEmpty() -> textTop - gapPx
                langText.isNotEmpty() -> langCapTop - gapPx
                else -> anchorA - h * 0.045f
            }
            if (bottomLine.isNotEmpty()) {
                logoBottom = min(logoBottom, textTop - tSize * 0.3f)
            }

            val boxW = w * 0.84f
            val boxH = h * 0.22f

            // 4. Logo PNG or Bold Wrapped Title Text
            if (logoBmp != null) {
                val scale = min(boxW / logoBmp.width, boxH / logoBmp.height)
                val dw = logoBmp.width * scale
                val dh = logoBmp.height * scale
                val dx = (w - dw) / 2f
                val dy = logoBottom - dh
                drawContrastAwareLogo(canvas, logoBmp, dx, dy, dw, dh, pal, light)
            } else if (!showPosterTitle && title.isNotBlank()) {
                drawWrappedTitle(canvas, title, w / 2f, logoBottom, boxW, w * 0.095f, if (light) pal.ink else Color.WHITE, light)
            }

            // 5. Bottom Genre + Rating Line & Language Caption
            val textFill = if (light) pal.ink else pal.textColor
            if (bottomLine.isNotEmpty()) {
                drawCenteredText(
                    canvas = canvas,
                    text = bottomLine,
                    cx = w / 2f,
                    y = textBase,
                    baseSize = tSize,
                    maxW = w * 0.92f,
                    color = withAlpha(textFill, if (langText.isNotEmpty()) 248 else 230),
                    bold = langText.isNotEmpty(),
                    letterSpacing = 0.02f,
                    lightTheme = light
                )
            }
            if (langText.isNotEmpty()) {
                drawCenteredText(
                    canvas = canvas,
                    text = langText,
                    cx = w / 2f,
                    y = langBase,
                    baseSize = lSize,
                    maxW = w * 0.72f,
                    color = withAlpha(textFill, if (light) 180 else 165),
                    bold = false,
                    letterSpacing = 0.20f,
                    lightTheme = light
                )
            }

            // 6. Top Pill Badge
            if (!topBadge.isNullOrBlank()) {
                drawTopBadge(canvas, w.toFloat(), topBadge, pal)
            }

            val baos = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            out.compress(Bitmap.CompressFormat.WEBP, 88, baos)
            out.recycle()
            return baos.toByteArray()
        } finally {
            posterBmp.recycle()
            logoBmp?.recycle()
        }
    }

    /** Legacy mode for non-TMDB posters: preserves artwork cleanly with subtle bottom gradient and language/top badge. */
    fun renderLegacyPoster(
        posterBytes: ByteArray,
        langBadge: String?,
        topBadge: String?,
        targetW: Int = 360
    ): ByteArray? {
        val posterBmp = BitmapFactory.decodeByteArray(posterBytes, 0, posterBytes.size) ?: return null
        try {
            val w = targetW.coerceIn(180, 750)
            val h = (w * 1.5f).roundToInt()
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val pal = analyzePoster(posterBmp)
            drawPosterSlice(canvas, posterBmp, w, h, 1.0f)

            val pillText = langBadge?.trim()?.takeIf { it.isNotBlank() }
            if (pillText != null) {
                val badgeH = (h * 0.06f).roundToInt().toFloat()
                val textSize = badgeH * 0.56f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.textSize = textSize
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    color = Color.WHITE
                }
                val leftPad = textSize * 0.55f
                val rightPad = textSize * 0.75f
                val textW = paint.measureText(pillText)
                val badgeW = min(w.toFloat(), textW + leftPad + rightPad)
                val badgeY = h - badgeH
                val radius = badgeH * 0.30f

                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = withAlpha(pal.fade, 238)
                }
                val path = android.graphics.Path().apply {
                    moveTo(0f, badgeY)
                    lineTo(badgeW - radius, badgeY)
                    quadTo(badgeW, badgeY, badgeW, badgeY + radius)
                    lineTo(badgeW, h.toFloat())
                    lineTo(0f, h.toFloat())
                    close()
                }
                canvas.drawPath(path, bgPaint)
                canvas.drawText(pillText, leftPad, badgeY + badgeH * 0.70f, paint)
            }

            if (!topBadge.isNullOrBlank()) {
                drawTopBadge(canvas, w.toFloat(), topBadge, pal)
            }

            val baos = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            out.compress(Bitmap.CompressFormat.WEBP, 88, baos)
            out.recycle()
            return baos.toByteArray()
        } finally {
            posterBmp.recycle()
        }
    }

    /** Ultra-fast dark-slate text poster fallback when neither TMDB nor a scraped image is available. */
    fun renderFallbackTextPoster(
        title: String,
        langBadge: String?,
        topBadge: String? = null,
        targetW: Int = 360
    ): ByteArray? {
        val cleanTitle = title.trim().ifBlank { return null }
        val w = targetW.coerceIn(180, 750)
        val h = (w * 1.5f).roundToInt()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val bgPaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(Color.parseColor("#161d2f"), Color.parseColor("#0c101b"), Color.parseColor("#1a1426")),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 95, 130, 235)
            style = Paint.Style.STROKE
            strokeWidth = max(2f, w * 0.008f)
        }
        canvas.drawRoundRect(
            RectF(w * 0.05f, h * 0.04f, w * 0.95f, h * 0.96f),
            w * 0.04f, w * 0.04f, accentPaint
        )

        val titleSize = w * 0.088f
        drawWrappedTitle(
            canvas = canvas,
            title = cleanTitle,
            cx = w * 0.5f,
            bottomY = h * 0.62f,
            maxW = w * 0.80f,
            titleSize = titleSize,
            color = Color.WHITE,
            lightTheme = false
        )

        val langText = langBadge?.trim()?.takeIf { it.isNotBlank() && it.lowercase() !in OFF_VALUES + "auto" }
        if (langText != null) {
            drawCenteredText(
                canvas = canvas,
                text = langText.uppercase(Locale.US),
                cx = w * 0.5f,
                y = h * 0.84f,
                baseSize = w * 0.045f,
                maxW = w * 0.80f,
                color = Color.parseColor("#b9c4df"),
                bold = true,
                letterSpacing = 0.08f,
                lightTheme = false
            )
        }

        if (!topBadge.isNullOrBlank()) {
            drawTopBadge(canvas, w.toFloat(), topBadge, DEFAULT_PALETTE)
        }

        val baos = ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        out.compress(Bitmap.CompressFormat.WEBP, 88, baos)
        out.recycle()
        return baos.toByteArray()
    }

    private fun drawPosterSlice(canvas: Canvas, src: Bitmap, w: Int, h: Int, zoom: Float) {
        val targetW = w * zoom
        val targetH = h * zoom
        val scale = max(targetW / src.width, targetH / src.height)
        val sw = src.width * scale
        val sh = src.height * scale
        val dx = (w - sw) / 2f
        val dy = if (zoom > 1.0f) 0f else (h - sh) / 2f
        val dst = RectF(dx, dy, dx + sw, dy + sh)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, null, dst, p)
    }

    private fun drawSmoothFade(canvas: Canvas, w: Float, y0: Float, y1: Float, baseColor: Int) {
        val stops = 15
        val colors = IntArray(stops)
        val positions = FloatArray(stops)
        val r = Color.red(baseColor)
        val g = Color.green(baseColor)
        val b = Color.blue(baseColor)
        for (i in 0 until stops) {
            val t = i.toFloat() / (stops - 1)
            positions[i] = t
            val x = (t / 0.88f).coerceIn(0f, 1f)
            val smooth = x * x * x * (x * (x * 6f - 15f) + 10f)
            colors[i] = Color.argb((smooth * 255f).roundToInt().coerceIn(0, 255), r, g, b)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, y0, 0f, y1, colors, positions, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, y0, w, y1, paint)
    }

    private fun drawContrastAwareLogo(
        canvas: Canvas,
        logo: Bitmap,
        x: Float,
        y: Float,
        dw: Float,
        dh: Float,
        pal: PaletteAnalysis,
        light: Boolean
    ) {
        val logoLum = analyzeLogoLum(logo)
        val bgLum = if (light) pal.fadeLightLum else pal.fadeLum
        val contrast = (max(logoLum, bgLum) + 0.05) / (min(logoLum, bgLum) + 0.05)
        val dst = RectF(x, y, x + dw, y + dh)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        when {
            light && contrast < 3.2 -> {
                val r = Color.red(pal.ink) / 255f
                val g = Color.green(pal.ink) / 255f
                val b = Color.blue(pal.ink) / 255f
                paint.colorFilter = ColorMatrixColorFilter(
                    floatArrayOf(
                        0f, 0f, 0f, 0f, r * 255f,
                        0f, 0f, 0f, 0f, g * 255f,
                        0f, 0f, 0f, 0f, b * 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }
            !light && logoLum < 0.02 -> {
                // Dark logo on dark fade -> crisp white tint
                paint.colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            0f, 0f, 0f, 0f, 255f,
                            0f, 0f, 0f, 0f, 255f,
                            0f, 0f, 0f, 0f, 255f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            !light && contrast < 3.2 -> {
                // Low-contrast colored logo -> subtle bright glow behind it
                val alphaBmp = logo.extractAlpha()
                val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    alpha = 185
                    maskFilter = BlurMaskFilter(max(3f, dw * 0.02f), BlurMaskFilter.Blur.NORMAL)
                }
                canvas.drawBitmap(alphaBmp, null, dst, glowPaint)
                alphaBmp.recycle()
            }
        }
        canvas.drawBitmap(logo, null, dst, paint)
    }

    private fun drawWrappedTitle(
        canvas: Canvas,
        title: String,
        cx: Float,
        bottomY: Float,
        maxW: Float,
        titleSize: Float,
        color: Int,
        lightTheme: Boolean
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = titleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            this.color = color
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f, 0f, 2f, if (lightTheme) Color.argb(170, 255, 255, 255) else Color.argb(140, 0, 0, 0))
        }
        val lines = wrapTextLines(title, paint, maxW).take(3)
        val lineStep = titleSize * 1.12f
        val lastBase = bottomY - titleSize * 0.15f
        for (i in lines.indices) {
            val y = lastBase - (lines.size - 1 - i) * lineStep
            canvas.drawText(lines[i], cx, y, paint)
        }
    }

    private fun drawCenteredText(
        canvas: Canvas,
        text: String,
        cx: Float,
        y: Float,
        baseSize: Float,
        maxW: Float,
        color: Int,
        bold: Boolean,
        letterSpacing: Float,
        lightTheme: Boolean
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = baseSize
            typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
            this.color = color
            this.letterSpacing = letterSpacing
            textAlign = Paint.Align.CENTER
            setShadowLayer(3f, 0f, 1.5f, if (lightTheme) Color.argb(160, 255, 255, 255) else Color.argb(180, 0, 0, 0))
        }
        val measured = paint.measureText(text)
        if (measured > maxW && measured > 0f) {
            paint.textSize = max(10f, baseSize * (maxW / measured))
        }
        canvas.drawText(text, cx, y, paint)
    }

    private fun drawTopBadge(canvas: Canvas, w: Float, badgeText: String, pal: PaletteAnalysis) {
        val baseSz = w * 0.054f
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = baseSz
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.02f
            textAlign = Paint.Align.CENTER
            color = if (pal.badgeLight) pal.ink else Color.WHITE
        }
        val measured = textPaint.measureText(badgeText)
        if (measured > w * 0.82f) {
            textPaint.textSize = max(10f, baseSz * (w * 0.82f / measured))
        }
        val sz = textPaint.textSize
        val bh = sz * 2.05f
        val padX = sz * 1.15f
        val bw = min(w - 20f, textPaint.measureText(badgeText) + padX * 2f)
        val r = min(bw / 2f, bh * 0.5f)
        val bx = (w - bw) / 2f

        val colA = if (pal.badgeLight) pal.badgeLA else pal.badgeA
        val colB = withAlpha(if (pal.badgeLight) pal.badgeLB else pal.badgeB, pal.badgeAlpha)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(bx, 0f, bx, bh, colA, colB, Shader.TileMode.CLAMP)
            setShadowLayer(6f, 0f, 3f, Color.argb(95, 0, 0, 0))
        }
        val path = android.graphics.Path().apply {
            moveTo(bx, 0f)
            lineTo(bx + bw, 0f)
            lineTo(bx + bw, bh - r)
            quadTo(bx + bw, bh, bx + bw - r, bh)
            lineTo(bx + r, bh)
            quadTo(bx, bh, bx, bh - r)
            close()
        }
        canvas.drawPath(path, bgPaint)
        val bounds = Rect()
        textPaint.getTextBounds(badgeText, 0, badgeText.length, bounds)
        val textY = bh / 2f - (bounds.top + bounds.bottom) / 2f
        canvas.drawText(badgeText, w / 2f, textY, textPaint)
    }

    private fun wrapTextLines(text: String, paint: Paint, maxW: Float): List<String> {
        val words = text.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxW) {
                current = candidate
            } else {
                if (current.isNotEmpty()) lines.add(current)
                current = word
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return lines
    }

    private fun relLum(rgb: IntArray): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(rgb[0]) + 0.7152 * lin(rgb[1]) + 0.0722 * lin(rgb[2])
    }

    private fun avgRgb(cells: List<IntArray>): IntArray {
        val n = max(1, cells.size)
        var r = 0
        var g = 0
        var b = 0
        for (c in cells) { r += c[0]; g += c[1]; b += c[2] }
        return intArrayOf(r / n, g / n, b / n)
    }

    private fun mixRgb(a: IntArray, b: IntArray, t: Double): IntArray =
        IntArray(3) { i -> (a[i] + (b[i] - a[i]) * t).roundToInt() }

    private fun fadeRgb(c: IntArray, useDom: Boolean, domH: Double, domS: Double): IntArray {
        val hsl = rgb2hsl(c)
        if (useDom && hsl[1] < 0.25) {
            return hsl2rgb(doubleArrayOf(domH, min(0.55, max(hsl[1], domS * 0.8)), 0.11))
        }
        return hsl2rgb(doubleArrayOf(hsl[0], min(0.6, hsl[1] * 0.9), min(0.085, max(0.03, hsl[2] * 0.2))))
    }

    private fun lightTone(c: IntArray): IntArray {
        val hsl = rgb2hsl(c)
        return hsl2rgb(doubleArrayOf(hsl[0], min(0.4, hsl[1] * 0.7), 0.93))
    }

    private fun badgeLightTones(c: IntArray): Pair<IntArray, IntArray> {
        val hsl = rgb2hsl(c)
        val sat = min(0.5, max(0.1, hsl[1] * 0.6))
        return hsl2rgb(doubleArrayOf(hsl[0], sat, 0.94)) to hsl2rgb(doubleArrayOf(hsl[0], sat, 0.86))
    }

    private fun badgeTones(c: IntArray, bright: Boolean): Pair<IntArray, IntArray> {
        val hsl = rgb2hsl(c)
        val sat = min(0.7, max(0.12, hsl[1] * 1.1))
        var l = min(0.34, max(0.17, hsl[2] * 0.58))
        if (bright) l = min(l, 0.22)
        return hsl2rgb(doubleArrayOf(hsl[0], sat, l + 0.05)) to hsl2rgb(doubleArrayOf(hsl[0], sat, max(0.11, l - 0.04)))
    }

    private fun rgb2hsl(rgb: IntArray): DoubleArray {
        val r = rgb[0] / 255.0
        val g = rgb[1] / 255.0
        val b = rgb[2] / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2.0
        var h = 0.0
        var s = 0.0
        if (mx != mn) {
            val d = mx - mn
            s = if (l > 0.5) d / (2.0 - mx - mn) else d / (mx + mn)
            h = when (mx) {
                r -> (g - b) / d + (if (g < b) 6.0 else 0.0)
                g -> (b - r) / d + 2.0
                else -> (r - g) / d + 4.0
            }
            h /= 6.0
        }
        return doubleArrayOf(h, s, l)
    }

    private fun hsl2rgb(hsl: DoubleArray): IntArray {
        val h = hsl[0]
        val s = hsl[1]
        val l = hsl[2]
        if (s == 0.0) {
            val v = (l * 255.0).roundToInt().coerceIn(0, 255)
            return intArrayOf(v, v, v)
        }
        fun hue2rgb(p: Double, q: Double, rawT: Double): Double {
            var t = rawT
            if (t < 0.0) t += 1.0
            if (t > 1.0) t -= 1.0
            return when {
                t < 1.0 / 6.0 -> p + (q - p) * 6.0 * t
                t < 0.5 -> q
                t < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - t) * 6.0
                else -> p
            }
        }
        val q = if (l < 0.5) l * (1.0 + s) else l + s - l * s
        val p = 2.0 * l - q
        return intArrayOf(
            (hue2rgb(p, q, h + 1.0 / 3.0) * 255.0).roundToInt().coerceIn(0, 255),
            (hue2rgb(p, q, h) * 255.0).roundToInt().coerceIn(0, 255),
            (hue2rgb(p, q, h - 1.0 / 3.0) * 255.0).roundToInt().coerceIn(0, 255)
        )
    }

    private fun toColorInt(rgb: IntArray): Int =
        Color.rgb(rgb[0].coerceIn(0, 255), rgb[1].coerceIn(0, 255), rgb[2].coerceIn(0, 255))

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
