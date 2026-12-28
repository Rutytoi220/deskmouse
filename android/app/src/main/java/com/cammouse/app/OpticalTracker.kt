package com.cammouse.app

import android.media.Image
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin optical desk tracker:
 *  - Centered square ROI extraction from Y plane (rowStride & pixelStride safe)
 *  - Crop modes:
 *      * 1:1 center crop (default): zero downsampling, maximum native DPI
 *      * Downsampled-wide: half of min(imgW, imgH) resampled into ROI (faster flicks)
 *  - Real-time sharpness (Laplacian variance) + ROI pixel stddev
 *  - Regularized 2D FFT phase correlation with Hann window + Gaussian 3-point sub-pixel refinement
 *  - Dual peak confidence (PSR + R_peak peak-to-second-peak ratio) and explicit gateReason
 */
class OpticalTracker(initialRoiSize: Int = 64) {

    data class TrackingResult(
        val dx: Float,
        val dy: Float,
        val confidence: Float,
        val sharpness: Float,
        val stddev: Float,
        val spectralEnergy: Float,
        val psr: Float,
        val rPeak: Float,
        val gateReason: String,
        val roiGray: ByteArray,
        val roiSize: Int,
        val cropSidePx: Int,
        val latencyMs: Float,
    )

    companion object {
        const val MIN_STDDEV_DEFAULT = 3.0f
        const val MIN_CONF_DEFAULT = 0.15f
        const val MIN_RPEAK_DEFAULT = 1.12f
        private const val SECOND_PEAK_EXCLUDE_RADIUS = 3

        /**
         * Rotate sensor-space (dx, dy) clockwise by [deg] (0, 90, 180, 270) into screen portrait axes.
         */
        fun rotateDelta(dx: Float, dy: Float, deg: Int): Pair<Float, Float> {
            return when (((deg % 360) + 360) % 360) {
                90 -> Pair(-dy, dx)
                180 -> Pair(-dx, -dy)
                270 -> Pair(dy, -dx)
                else -> Pair(dx, dy)
            }
        }
    }

    private var roiSize: Int = if (initialRoiSize == 96) 96 else 64
    private var fftSize: Int = if (roiSize == 96) 128 else 64

    private var roiBytes = ByteArray(roiSize * roiSize)
    private var hann1D = FloatArray(roiSize)

    private var prevRe = FloatArray(fftSize * fftSize)
    private var prevIm = FloatArray(fftSize * fftSize)
    private var currRe = FloatArray(fftSize * fftSize)
    private var currIm = FloatArray(fftSize * fftSize)
    private var crossRe = FloatArray(fftSize * fftSize)
    private var crossIm = FloatArray(fftSize * fftSize)
    private var rawCrossRe = FloatArray(fftSize * fftSize)
    private var rawCrossIm = FloatArray(fftSize * fftSize)
    private var rawMag = FloatArray(fftSize * fftSize)

    private var lineRe = FloatArray(fftSize)
    private var lineIm = FloatArray(fftSize)
    private var bitRev = IntArray(fftSize)
    private var cosTable = FloatArray(fftSize / 2)
    private var sinTable = FloatArray(fftSize / 2)

    private var hasPrev = false

    init {
        configure(roiSize)
    }

    @Synchronized
    fun setRoiSize(size: Int) {
        val target = if (size == 96) 96 else 64
        if (target != roiSize) {
            configure(target)
        }
    }

    @Synchronized
    fun getRoiSize(): Int = roiSize

    @Synchronized
    fun reset() {
        hasPrev = false
    }

    private fun configure(size: Int) {
        roiSize = size
        fftSize = if (size == 96) 128 else 64
        roiBytes = ByteArray(roiSize * roiSize)
        hann1D = FloatArray(roiSize) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (roiSize - 1)))).toFloat()
        }

        val total = fftSize * fftSize
        prevRe = FloatArray(total)
        prevIm = FloatArray(total)
        currRe = FloatArray(total)
        currIm = FloatArray(total)
        crossRe = FloatArray(total)
        crossIm = FloatArray(total)
        rawCrossRe = FloatArray(total)
        rawCrossIm = FloatArray(total)
        rawMag = FloatArray(total)
        lineRe = FloatArray(fftSize)
        lineIm = FloatArray(fftSize)

        bitRev = IntArray(fftSize)
        val bits = Integer.numberOfTrailingZeros(fftSize)
        for (i in 0 until fftSize) {
            bitRev[i] = Integer.reverse(i) ushr (32 - bits)
        }

        cosTable = FloatArray(fftSize / 2)
        sinTable = FloatArray(fftSize / 2)
        for (k in 0 until fftSize / 2) {
            val angle = -2.0 * PI * k / fftSize
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }

        hasPrev = false
    }

    @Synchronized
    fun process(
        image: Image,
        cropWideDownsample: Boolean = false,
        minSharpness: Float = 2.0f,
        minStddev: Float = MIN_STDDEV_DEFAULT,
        confThreshold: Float = MIN_CONF_DEFAULT,
        minRPeak: Float = MIN_RPEAK_DEFAULT,
    ): TrackingResult {
        val startNs = System.nanoTime()

        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val imgW = image.width
        val imgH = image.height

        val n = roiSize
        val cropSide = if (cropWideDownsample) {
            (minOf(imgW, imgH) / 2).coerceAtLeast(n)
        } else {
            // 1:1 center crop (no downsampling) for maximum native DPI
            n.coerceAtMost(minOf(imgW, imgH))
        }
        val startX = (imgW - cropSide) / 2
        val startY = (imgH - cropSide) / 2
        val step = cropSide.toFloat() / n.toFloat()

        val roi = roiBytes
        for (ry in 0 until n) {
            val sy = if (cropSide == n) {
                (startY + ry).coerceIn(0, imgH - 1)
            } else {
                (startY + (ry * step)).toInt().coerceIn(0, imgH - 1)
            }
            val rowBase = sy * rowStride
            val outBase = ry * n
            for (rx in 0 until n) {
                val sx = if (cropSide == n) {
                    (startX + rx).coerceIn(0, imgW - 1)
                } else {
                    (startX + (rx * step)).toInt().coerceIn(0, imgW - 1)
                }
                roi[outBase + rx] = buf.get(rowBase + sx * pixelStride)
            }
        }

        return processRoi(
            roi = roi,
            cropSidePx = cropSide,
            startNs = startNs,
            minSharpness = minSharpness,
            minStddev = minStddev,
            confThreshold = confThreshold,
            minRPeak = minRPeak,
        )
    }

    /**
     * Core tracking entry point operating directly on a [roiSize]x[roiSize] grayscale buffer.
     * Also usable from JVM unit tests for fractional shift verification.
     */
    @Synchronized
    fun processRoi(
        roi: ByteArray,
        cropSidePx: Int = roiSize,
        startNs: Long = System.nanoTime(),
        minSharpness: Float = 2.0f,
        minStddev: Float = MIN_STDDEV_DEFAULT,
        confThreshold: Float = MIN_CONF_DEFAULT,
        minRPeak: Float = MIN_RPEAK_DEFAULT,
    ): TrackingResult {
        val n = roiSize
        var meanSum = 0.0
        var sqSum = 0.0
        val countPx = n * n
        for (i in 0 until countPx) {
            val v = roi[i].toInt() and 0xFF
            meanSum += v
            sqSum += (v * v).toDouble()
        }
        val totalPixels = countPx.toDouble()
        val mean = (meanSum / totalPixels).toFloat()
        val variance = ((sqSum / totalPixels) - (mean * mean)).coerceAtLeast(0.0)
        val stddev = sqrt(variance).toFloat()
        val sharpness = computeLaplacianVariance(roi, n)

        val f = fftSize
        val re = currRe
        val im = currIm
        re.fill(0f)
        im.fill(0f)
        val offset = (f - n) / 2

        for (ry in 0 until n) {
            val wy = hann1D[ry]
            val srcBase = ry * n
            val dstBase = (ry + offset) * f + offset
            for (rx in 0 until n) {
                val v = (roi[srcBase + rx].toInt() and 0xFF) - mean
                re[dstBase + rx] = v * wy * hann1D[rx]
            }
        }

        fft2D(re, im, f, inverse = false)

        var dx = 0f
        var dy = 0f
        var confidence = 0f
        var spectralEnergy = 0f
        var psr = 0f
        var rPeak = 0f
        var gateReason = "ok"

        val isDark = stddev < minStddev
        val isBlur = sharpness < minSharpness

        if (isDark) {
            gateReason = "dark"
        } else if (isBlur) {
            gateReason = "blur"
        } else if (hasPrev) {
            val total = f * f
            val pRe = prevRe
            val pIm = prevIm
            val rRe = rawCrossRe
            val rIm = rawCrossIm
            val mags = rawMag

            var magSum = 0.0
            var magMax = 0f
            for (i in 0 until total) {
                val a = re[i]
                val b = im[i]
                val c = pRe[i]
                val d = pIm[i]
                val rr = a * c + b * d
                val ii = b * c - a * d
                val mag = sqrt(rr * rr + ii * ii)
                rRe[i] = rr
                rIm[i] = ii
                mags[i] = mag
                magSum += mag
                if (mag > magMax) magMax = mag
            }

            val meanMag = (magSum / total).toFloat()
            spectralEnergy = meanMag

            // Regularized denominator scaled to spectral energy to suppress flat noise amplification
            val regEps = maxOf(meanMag * 0.25f, magMax * 0.005f, 1e-2f)

            val cRe = crossRe
            val cIm = crossIm
            for (i in 0 until total) {
                val denom = mags[i] + regEps
                cRe[i] = rRe[i] / denom
                cIm[i] = rIm[i] / denom
            }

            fft2D(cRe, cIm, f, inverse = true)

            var maxVal = -1f
            var maxX = 0
            var maxY = 0
            var sum = 0.0
            var sumSq = 0.0

            for (y in 0 until f) {
                val rowBase = y * f
                for (x in 0 until f) {
                    val v = cRe[rowBase + x]
                    sum += v
                    sumSq += v * v
                    if (v > maxVal) {
                        maxVal = v
                        maxX = x
                        maxY = y
                    }
                }
            }

            var secondVal = 0f
            val ex = SECOND_PEAK_EXCLUDE_RADIUS
            for (y in 0 until f) {
                val dyWrap = minOf(abs(y - maxY), f - abs(y - maxY))
                val rowBase = y * f
                for (x in 0 until f) {
                    val dxWrap = minOf(abs(x - maxX), f - abs(x - maxX))
                    if (dxWrap <= ex && dyWrap <= ex) continue
                    val v = cRe[rowBase + x]
                    if (v > secondVal) {
                        secondVal = v
                    }
                }
            }

            rPeak = if (maxVal > 1e-6f && secondVal > 1e-6f) {
                maxVal / secondVal
            } else if (maxVal > 1e-6f) {
                10f
            } else {
                0f
            }

            val count = total.toDouble()
            val pMean = sum / count
            val pVar = (sumSq / count) - (pMean * pMean)
            val pStd = sqrt(pVar.coerceAtLeast(1e-12))
            psr = ((maxVal - pMean) / pStd).toFloat()

            val peakConf = (maxVal * 2.5f).coerceIn(0f, 1f)
            val psrConf = ((psr - 3f) / 14f).coerceIn(0f, 1f)
            confidence = (0.5f * peakConf + 0.5f * psrConf).coerceIn(0f, 1f)

            if (confidence < confThreshold) {
                gateReason = "low_conf"
            } else if (rPeak < minRPeak) {
                gateReason = "low_rpeak"
            } else {
                val left = cRe[maxY * f + ((maxX - 1 + f) and (f - 1))]
                val right = cRe[maxY * f + ((maxX + 1) and (f - 1))]
                val up = cRe[((maxY - 1 + f) and (f - 1)) * f + maxX]
                val down = cRe[((maxY + 1) and (f - 1)) * f + maxX]

                val subX = subPixelPeak(left, maxVal, right)
                val subY = subPixelPeak(up, maxVal, down)

                var shiftX = maxX + subX
                var shiftY = maxY + subY
                val half = f / 2f
                if (shiftX > half) shiftX -= f
                if (shiftY > half) shiftY -= f

                dx = -shiftX
                dy = -shiftY
            }
        } else {
            gateReason = "warmup"
        }

        System.arraycopy(re, 0, prevRe, 0, f * f)
        System.arraycopy(im, 0, prevIm, 0, f * f)
        hasPrev = true

        val latencyMs = (System.nanoTime() - startNs) / 1_000_000f
        return TrackingResult(
            dx = dx,
            dy = dy,
            confidence = confidence,
            sharpness = sharpness,
            stddev = stddev,
            spectralEnergy = spectralEnergy,
            psr = psr,
            rPeak = rPeak,
            gateReason = gateReason,
            roiGray = roi,
            roiSize = n,
            cropSidePx = cropSidePx,
            latencyMs = latencyMs,
        )
    }

    /**
     * Gaussian 3-point log sub-pixel peak estimator (less peak-locking bias than linear parabola
     * on sharp phase-correlation spikes), with parabolic fallback if neighbors are non-positive.
     */
    internal fun subPixelPeak(left: Float, center: Float, right: Float): Float {
        if (left > 1e-6f && center > 1e-6f && right > 1e-6f) {
            val ll = ln(left.toDouble())
            val lc = ln(center.toDouble())
            val lr = ln(right.toDouble())
            val denom = ll - 2.0 * lc + lr
            if (abs(denom) > 1e-9) {
                return (0.5 * (ll - lr) / denom).toFloat().coerceIn(-0.5f, 0.5f)
            }
        }
        val denom = left - 2f * center + right
        return if (abs(denom) > 1e-6f) {
            (0.5f * (left - right) / denom).coerceIn(-0.5f, 0.5f)
        } else {
            0f
        }
    }

    private fun computeLaplacianVariance(roi: ByteArray, n: Int): Float {
        if (n < 3) return 0f
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until n - 1) {
            val row = y * n
            for (x in 1 until n - 1) {
                val c = roi[row + x].toInt() and 0xFF
                val l = roi[row + x - 1].toInt() and 0xFF
                val r = roi[row + x + 1].toInt() and 0xFF
                val u = roi[row - n + x].toInt() and 0xFF
                val d = roi[row + n + x].toInt() and 0xFF
                val lap = (l + r + u + d - 4 * c).toDouble()
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0).toFloat()
    }

    private fun fft2D(re: FloatArray, im: FloatArray, n: Int, inverse: Boolean) {
        val lr = lineRe
        val li = lineIm

        for (y in 0 until n) {
            val base = y * n
            System.arraycopy(re, base, lr, 0, n)
            System.arraycopy(im, base, li, 0, n)
            fft1D(lr, li, n, inverse)
            System.arraycopy(lr, 0, re, base, n)
            System.arraycopy(li, 0, im, base, n)
        }

        for (x in 0 until n) {
            for (y in 0 until n) {
                val idx = y * n + x
                lr[y] = re[idx]
                li[y] = im[idx]
            }
            fft1D(lr, li, n, inverse)
            for (y in 0 until n) {
                val idx = y * n + x
                re[idx] = lr[y]
                im[idx] = li[y]
            }
        }
    }

    private fun fft1D(re: FloatArray, im: FloatArray, n: Int, inverse: Boolean) {
        val br = bitRev
        for (i in 0 until n) {
            val j = br[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val cTab = cosTable
        val sTab = sinTable
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val step = n / len
            var i = 0
            while (i < n) {
                var k = 0
                var tIdx = 0
                while (k < half) {
                    val wr = cTab[tIdx]
                    val wi = if (inverse) -sTab[tIdx] else sTab[tIdx]
                    val even = i + k
                    val odd = even + half
                    val or = re[odd]
                    val oi = im[odd]
                    val tr = wr * or - wi * oi
                    val ti = wr * oi + wi * or
                    re[odd] = re[even] - tr
                    im[odd] = im[even] - ti
                    re[even] += tr
                    im[even] += ti
                    k++
                    tIdx += step
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1f / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
