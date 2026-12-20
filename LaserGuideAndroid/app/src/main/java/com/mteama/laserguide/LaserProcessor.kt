package com.mteama.laserguide

import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import kotlin.math.*

/**
 * Exact 1:1 port of the OpenCV detection, white-core + halo verification,
 * distance-transform weighted centroid, zoom-from-circle-center, and HUD
 * drawing logic from main.py.
 */
class LaserProcessor(private val settings: LaserSettings) {

    private val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))

    var wasCentered: Boolean = false
        private set

    // Calibration state
    var isCalibrating: Boolean = false
        private set
    private val calibSamples = mutableListOf<Point>()
    private var calibStartMs: Long = 0L
    private val calibDurationMs: Long = 1500L

    data class BeamResult(
        val bx: Double,
        val by: Double,
        val contour: MatOfPoint,
        val area: Double,
        val coreFound: Boolean,
        val coverage: Double
    )

    data class ProcessOutput(
        val frameBgr: Mat,
        val maskSmall: Mat,
        val infoText: String,
        val justCentered: Boolean,
        val calibFinished: Pair<Int, Int>? = null,
        val calibFailedNoBeam: Boolean = false
    )

    fun startCalibration() {
        if (isCalibrating) return
        isCalibrating = true
        calibSamples.clear()
        calibStartMs = System.currentTimeMillis()
    }

    private fun maskHsv(hsv: Mat): Mat {
        val sMin = settings.sMin.toDouble()
        val vMin = LaserSettings.V_MIN
        val m1 = Mat()
        val m2 = Mat()
        Core.inRange(hsv, Scalar(LaserSettings.RED_LO_1, sMin, vMin), Scalar(LaserSettings.RED_HI_1, 255.0, 255.0), m1)
        Core.inRange(hsv, Scalar(LaserSettings.RED_LO_2, sMin, vMin), Scalar(LaserSettings.RED_HI_2, 255.0, 255.0), m2)
        val m = Mat()
        Core.bitwise_or(m1, m2, m)
        m1.release()
        m2.release()
        Imgproc.GaussianBlur(m, m, Size(5.0, 5.0), 0.0)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, kernel)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, kernel)
        return m
    }

    private fun maskWhite(hsv: Mat): Mat {
        val sMax = settings.whiteSMax.toDouble()
        val vMin = settings.whiteMin.toDouble()
        val m = Mat()
        Core.inRange(hsv, Scalar(0.0, 0.0, vMin), Scalar(180.0, sMax, 255.0), m)
        Imgproc.GaussianBlur(m, m, Size(3.0, 3.0), 0.0)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, kernel, Point(-1.0, -1.0), 1)
        Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, kernel, Point(-1.0, -1.0), 2)
        return m
    }

    /**
     * Distance-transform weighted centroid for sub-pixel accuracy.
     * Falls back to contour moments if DT fails.
     */
    private fun weightedCenter(contour: MatOfPoint, maskSize: Size): Point? {
        val rect = Imgproc.boundingRect(contour)
        if (rect.width == 0 || rect.height == 0) return null

        val pad = 2
        val x0 = max(0, rect.x - pad)
        val y0 = max(0, rect.y - pad)
        val x1 = min(maskSize.width.toInt(), rect.x + rect.width + pad)
        val y1 = min(maskSize.height.toInt(), rect.y + rect.height + pad)
        val roiW = x1 - x0
        val roiH = y1 - y0
        if (roiW <= 0 || roiH <= 0) return null

        val roi = Mat.zeros(roiH, roiW, CvType.CV_8UC1)
        val pts = contour.toArray()
        for (p in pts) {
            p.x -= x0
            p.y -= y0
        }
        val shifted = MatOfPoint(*pts)
        Imgproc.drawContours(roi, listOf(shifted), -1, Scalar(255.0), -1)
        shifted.release()

        val dist = Mat()
        Imgproc.distanceTransform(roi, dist, Imgproc.DIST_L2, 5)

        var total = 0.0
        var sumX = 0.0
        var sumY = 0.0
        val roiData = ByteArray(roiW * roiH)
        val distData = FloatArray(roiW * roiH)
        roi.get(0, 0, roiData)
        dist.get(0, 0, distData)
        roi.release()
        dist.release()

        for (y in 0 until roiH) {
            val rowOff = y * roiW
            for (x in 0 until roiW) {
                val idx = rowOff + x
                if (roiData[idx].toInt() and 0xFF > 0) {
                    val w = distData[idx].toDouble()
                    total += w
                    sumX += x * w
                    sumY += y * w
                }
            }
        }

        if (total <= 0.0) {
            val M = Imgproc.moments(contour)
            if (M.m00 == 0.0) return null
            return Point(M.m10 / M.m00, M.m01 / M.m00)
        }
        return Point(sumX / total + x0, sumY / total + y0)
    }

    private fun verifyLaserHalo(
        redMask: Mat,
        cx: Double,
        cy: Double,
        zoom: Double
    ): Double {
        val h = redMask.rows()
        val w = redMask.cols()
        val rIn = (settings.haloRMin * zoom).toInt()
        val rOut = (settings.haloRMax * zoom).toInt()
        if (rOut <= rIn) return 0.0

        val data = ByteArray(w * h)
        redMask.get(0, 0, data)

        val nDirs = 120
        var hits = 0
        for (i in 0 until nDirs) {
            val theta = (2.0 * PI * i) / nDirs
            val dx = cos(theta)
            val dy = sin(theta)
            var found = false
            for (r in rIn..rOut) {
                val x = (cx + dx * r).roundToInt()
                val y = (cy + dy * r).roundToInt()
                if (x in 0 until w && y in 0 until h) {
                    if ((data[y * w + x].toInt() and 0xFF) > 0) {
                        found = true
                        break
                    }
                }
            }
            if (found) hits++
        }
        return 100.0 * hits / nDirs
    }

    private fun findWhiteCore(
        whiteMask: Mat,
        redContour: MatOfPoint,
        redMask: Mat,
        zoom: Double
    ): Triple<Double, Double, Double>? {
        val redBin = Mat.zeros(redMask.size(), CvType.CV_8UC1)
        Imgproc.drawContours(redBin, listOf(redContour), -1, Scalar(255.0), -1)
        val whiteInRed = Mat()
        Core.bitwise_and(whiteMask, redBin, whiteInRed)
        redBin.release()

        val wcnts = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(whiteInRed, wcnts, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        hierarchy.release()
        whiteInRed.release()

        if (wcnts.isEmpty()) return null
        wcnts.sortByDescending { Imgproc.contourArea(it) }
        val minWhiteArea = 5.0 * zoom * zoom

        for (wc in wcnts) {
            val warea = Imgproc.contourArea(wc)
            if (warea < minWhiteArea) continue
            val center = weightedCenter(wc, whiteMask.size()) ?: continue
            val coverage = verifyLaserHalo(redMask, center.x, center.y, zoom)
            return Triple(center.x, center.y, coverage)
        }
        return null
    }

    private fun findBeam(
        maskRed: Mat,
        hsv: Mat,
        zoom: Double
    ): Pair<BeamResult?, Triple<Int, Int, Int>> {
        val cnts = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(maskRed, cnts, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        hierarchy.release()

        if (cnts.isEmpty()) return Pair(null, Triple(0, 0, 0))

        val areaMin = settings.minArea * zoom * zoom
        val aspectMin = settings.aspectMin
        val filt = settings.filterShape
        val nTotal = cnts.size
        var nArea = 0
        var nShape = 0
        var best: MatOfPoint? = null
        var bestArea = 0.0

        for (c in cnts) {
            val a = Imgproc.contourArea(c)
            if (a < areaMin) continue
            nArea++
            if (filt) {
                val r = Imgproc.boundingRect(c)
                if (r.width == 0 || r.height == 0) continue
                val ratio = min(r.width, r.height).toDouble() / max(r.width, r.height).toDouble()
                if (ratio < aspectMin) {
                    nShape++
                    continue
                }
            }
            if (a > bestArea) {
                bestArea = a
                best = c
            }
        }

        if (best == null) return Pair(null, Triple(nTotal, nArea, nShape))

        val redCenter = weightedCenter(best, maskRed.size()) ?: run {
            val M = Imgproc.moments(best)
            if (M.m00 == 0.0) return Pair(null, Triple(nTotal, nArea, nShape))
            Point(M.m10 / M.m00, M.m01 / M.m00)
        }

        if (settings.useWhiteCore) {
            val white = maskWhite(hsv)
            val core = findWhiteCore(white, best, maskRed, zoom)
            white.release()
            if (core != null) {
                return Pair(
                    BeamResult(core.first, core.second, best, bestArea, true, core.third),
                    Triple(nTotal, nArea, nShape)
                )
            }
        }

        return Pair(
            BeamResult(redCenter.x, redCenter.y, best, bestArea, false, 0.0),
            Triple(nTotal, nArea, nShape)
        )
    }

    /**
     * Main processing function called per frame.
     * Zoom is strictly centered around (centerX, centerY) — the center of the circle.
     */
    fun process(rawBgr: Mat): ProcessOutput {
        val W = LaserSettings.W
        val H = LaserSettings.H
        val frame = Mat()
        Imgproc.resize(rawBgr, frame, Size(W.toDouble(), H.toDouble()))

        val cxOrig = settings.centerX
        val cyOrig = settings.centerY
        val tolOrig = settings.centerTol
        val roiROrig = settings.roiRadius

        // Disable zoom during calibration for full-frame visibility
        val zoomActive = settings.enlargeCircle && !isCalibrating
        val zoomFactor = if (zoomActive) 2.0 else 1.0

        val cx: Int
        val cy: Int
        val roiR: Int
        val tol: Int

        // ---- Step 1: Digital Zoom strictly from the CENTER OF THE CIRCLE ----
        if (zoomActive) {
            val cropW = (W / zoomFactor).toInt()
            val cropH = (H / zoomFactor).toInt()
            val halfW = cropW / 2
            val halfH = cropH / 2

            // Pad with black border only when circle center is close to an edge
            // so the circle center ALWAYS stays dead-center during zoom.
            val padLeft = max(0, halfW - cxOrig)
            val padTop = max(0, halfH - cyOrig)
            val padRight = max(0, (cxOrig + halfW) - W)
            val padBottom = max(0, (cyOrig + halfH) - H)

            val src = if (padLeft > 0 || padTop > 0 || padRight > 0 || padBottom > 0) {
                val padded = Mat()
                Core.copyMakeBorder(
                    frame, padded,
                    padTop, padBottom, padLeft, padRight,
                    Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0)
                )
                padded
            } else {
                frame
            }

            val x1 = (cxOrig + padLeft) - halfW
            val y1 = (cyOrig + padTop) - halfH
            val cropped = Mat(src, Rect(x1, y1, cropW, cropH))
            Imgproc.resize(cropped, frame, Size(W.toDouble(), H.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
            cropped.release()
            if (src !== frame) src.release()

            cx = W / 2
            cy = H / 2
            roiR = (roiROrig * zoomFactor).toInt()
            tol = (tolOrig * zoomFactor).toInt()
        } else {
            cx = cxOrig
            cy = cyOrig
            roiR = roiROrig
            tol = tolOrig
        }

        val whiteMode = settings.useWhiteCore

        // ---- Step 2: Detection ----
        val hsv = Mat()
        Imgproc.cvtColor(frame, hsv, Imgproc.COLOR_BGR2HSV)
        val maskFull = maskHsv(hsv)

        val mask: Mat = if (isCalibrating) {
            maskFull
        } else {
            val roi = Mat.zeros(maskFull.size(), CvType.CV_8UC1)
            Imgproc.circle(roi, Point(cx.toDouble(), cy.toDouble()), roiR, Scalar(255.0), -1)
            val masked = Mat()
            Core.bitwise_and(maskFull, roi, masked)
            roi.release()
            maskFull.release()
            masked
        }

        // ---- Center markers ----
        val roiColor = if (zoomActive) Scalar(255.0, 200.0, 0.0) else Scalar(180.0, 180.0, 60.0)
        val roiThickness = if (zoomActive) 2 else 1
        Imgproc.circle(frame, Point(cx.toDouble(), cy.toDouble()), roiR, roiColor, roiThickness, Imgproc.LINE_AA)
        Imgproc.circle(frame, Point(cx.toDouble(), cy.toDouble()), tol, Scalar(255.0, 255.0, 0.0), 2, Imgproc.LINE_AA)
        Imgproc.drawMarker(frame, Point(cx.toDouble(), cy.toDouble()), Scalar(255.0, 255.0, 0.0), Imgproc.MARKER_CROSS, 15, 1)

        if (zoomActive) {
            Imgproc.putText(
                frame, "ZOOM ${zoomFactor.toInt()}x",
                Point(10.0, 60.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.8,
                Scalar(255.0, 200.0, 0.0), 2, Imgproc.LINE_AA
            )
        }

        val (det, stats) = findBeam(mask, hsv, zoomFactor)
        val (nTotal, nArea, nShape) = stats
        hsv.release()

        var justCentered = false
        val infoText: String
        val zoomTxt = if (zoomActive) " (Zoom ${zoomFactor.toInt()}x)" else ""
        val modeTxt = if (whiteMode) "White+Red" else "Red only"

        if (det != null) {
            val bi = Point(det.bx.roundToInt().toDouble(), det.by.roundToInt().toDouble())
            val ex = det.bx - cx
            val ey = det.by - cy
            val dist = hypot(ex, ey)
            val centered = dist <= tol

            if (isCalibrating) {
                calibSamples.add(Point(det.bx, det.by))
            }

            if (centered && !wasCentered) {
                justCentered = true
            }
            wasCentered = centered

            val color = if (centered) Scalar(0.0, 220.0, 0.0) else Scalar(0.0, 60.0, 255.0)
            Imgproc.drawContours(frame, listOf(det.contour), -1, color, 1)
            val cc = Point()
            val cr = FloatArray(1)
            val c2f = MatOfPoint2f(*det.contour.toArray())
            Imgproc.minEnclosingCircle(c2f, cc, cr)
            c2f.release()
            Imgproc.circle(frame, cc, cr[0].toInt() + 4, color, 2, Imgproc.LINE_AA)
            Imgproc.circle(frame, bi, 3, color, -1)

            if (whiteMode && det.coreFound) {
                Imgproc.circle(frame, bi, 5, Scalar(255.0, 255.0, 255.0), 2, Imgproc.LINE_AA)
                Imgproc.circle(frame, bi, 2, Scalar(255.0, 255.0, 255.0), -1, Imgproc.LINE_AA)
                val haloVisualR = (settings.haloRMax * zoomFactor).toInt()
                Imgproc.circle(frame, bi, haloVisualR, Scalar(0.0, 220.0, 0.0), 1, Imgproc.LINE_AA)
                Imgproc.putText(
                    frame, "Halo ${det.coverage.roundToInt()}%",
                    Point(bi.x + 10, bi.y - 10),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.45, Scalar(0.0, 220.0, 0.0), 1, Imgproc.LINE_AA
                )
            }

            if (!centered) {
                Imgproc.arrowedLine(
                    frame, bi, Point(cx.toDouble(), cy.toDouble()),
                    Scalar(0.0, 200.0, 255.0), 2, Imgproc.LINE_AA, 0, 0.20
                )
            }

            // ---- HUD ----
            val hudW = 480
            val hudH = 100
            val hudX = (W - hudW) / 2
            val hudY = H - hudH - 10
            val overlay = frame.clone()
            Imgproc.rectangle(
                overlay,
                Point(hudX.toDouble(), hudY.toDouble()),
                Point((hudX + hudW).toDouble(), (hudY + hudH).toDouble()),
                Scalar(20.0, 20.0, 20.0), -1
            )
            Core.addWeighted(overlay, 0.88, frame, 0.12, 0.0, frame)
            overlay.release()
            Imgproc.rectangle(
                frame,
                Point(hudX.toDouble(), hudY.toDouble()),
                Point((hudX + hudW).toDouble(), (hudY + hudH).toDouble()),
                Scalar(120.0, 120.0, 120.0), 1
            )

            if (centered) {
                Imgproc.putText(
                    frame, "CENTERED",
                    Point((hudX + 110).toDouble(), (hudY + 65).toDouble()),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 1.4, Scalar(0.0, 220.0, 0.0), 3, Imgproc.LINE_AA
                )
                Imgproc.putText(
                    frame, "OK",
                    Point((hudX + 380).toDouble(), (hudY + 65).toDouble()),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 1.0, Scalar(0.0, 220.0, 0.0), 2, Imgproc.LINE_AA
                )
            } else {
                Imgproc.putText(
                    frame, "NOT CENTERED",
                    Point((hudX + 115).toDouble(), (hudY + 42).toDouble()),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.9, Scalar(0.0, 60.0, 255.0), 2, Imgproc.LINE_AA
                )
                val dir = buildString {
                    if (ex < -tol) append("LEFT ")
                    else if (ex > tol) append("RIGHT ")
                    if (ey < -tol) append("UP ")
                    else if (ey > tol) append("DOWN ")
                }.trim()
                Imgproc.putText(
                    frame, "$dir  |  ${"%.1f".format(dist)} px",
                    Point((hudX + 80).toDouble(), (hudY + 80).toDouble()),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.7, Scalar(0.0, 200.0, 255.0), 2, Imgproc.LINE_AA
                )
            }

            val coreTxt = if (det.coreFound) "✓ white + halo ${det.coverage.roundToInt()}%" else "✗ red only"
            infoText = " Mode: $modeTxt\n" +
                " dx  : ${"%+.1f".format(ex)} px\n" +
                " dy  : ${"%+.1f".format(ey)} px\n" +
                " Dist: ${"%.1f".format(dist)} px\n" +
                " Area: ${det.area.toInt()} px²\n" +
                " ROI : $roiR px$zoomTxt\n" +
                " Core: $coreTxt\n" +
                " ${Translations.t(settings.lang, "blobs")}: $nTotal  (✓ $nArea | ✗ $nShape)"
        } else {
            wasCentered = false
            Imgproc.putText(
                frame, "NO LASER IN ROI",
                Point(10.0, 28.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.7,
                Scalar(0.0, 60.0, 255.0), 2, Imgproc.LINE_AA
            )
            infoText = " Mode: $modeTxt\n" +
                " ${Translations.t(settings.lang, "no_laser")}\n" +
                " ROI : $roiR px$zoomTxt\n" +
                " ${Translations.t(settings.lang, "blobs")}: $nTotal  (✓ $nArea | ✗ $nShape)"
        }

        // ---- Calibration progress / finish ----
        var calibFinished: Pair<Int, Int>? = null
        var calibFailed = false
        if (isCalibrating) {
            val elapsedMs = System.currentTimeMillis() - calibStartMs
            val n = calibSamples.size
            if (elapsedMs >= calibDurationMs && n >= 10) {
                isCalibrating = false
                val xs = calibSamples.map { it.x }.sorted()
                val ys = calibSamples.map { it.y }.sorted()
                val avgX = median(xs).roundToInt().coerceIn(0, W)
                val avgY = median(ys).roundToInt().coerceIn(0, H)
                settings.centerX = avgX
                settings.centerY = avgY
                calibSamples.clear()
                calibFinished = Pair(avgX, avgY)
            } else if (elapsedMs >= calibDurationMs * 3 && n < 5) {
                isCalibrating = false
                calibSamples.clear()
                calibFailed = true
            } else {
                if (n > 0) {
                    val px = median(calibSamples.map { it.x }.sorted()).roundToInt()
                    val py = median(calibSamples.map { it.y }.sorted()).roundToInt()
                    Imgproc.drawMarker(
                        frame, Point(px.toDouble(), py.toDouble()),
                        Scalar(0.0, 255.0, 255.0), Imgproc.MARKER_TILTED_CROSS, 28, 2, Imgproc.LINE_AA
                    )
                    Imgproc.line(
                        frame, Point(cx.toDouble(), cy.toDouble()),
                        Point(px.toDouble(), py.toDouble()),
                        Scalar(0.0, 200.0, 255.0), 1, Imgproc.LINE_AA
                    )
                }
                val sec = "%.1f".format(elapsedMs / 1000.0)
                Imgproc.putText(
                    frame, "CALIBRATING... $n samples  (${sec}s)",
                    Point(10.0, 90.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.65,
                    Scalar(255.0, 200.0, 0.0), 2, Imgproc.LINE_AA
                )
            }
        }

        Imgproc.putText(
            frame, "M. teama  |  01093087546",
            Point(10.0, (H - 10).toDouble()),
            Imgproc.FONT_HERSHEY_SIMPLEX, 0.45, Scalar(150.0, 150.0, 150.0), 1, Imgproc.LINE_AA
        )

        val maskSmall = Mat()
        Imgproc.resize(mask, maskSmall, Size(160.0, 120.0))
        mask.release()

        return ProcessOutput(frame, maskSmall, infoText, justCentered, calibFinished, calibFailed)
    }

    private fun median(sorted: List<Double>): Double {
        if (sorted.isEmpty()) return 0.0
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}
