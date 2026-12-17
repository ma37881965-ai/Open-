package com.dls.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.dls.autopilot.config.BotConfig
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

enum class ScreenState {
    IN_MATCH,
    HALF_TIME,
    TEAM_MANAGEMENT,
    REWARD_OR_MENU,
    REPLAY_OR_AD,
    AD_OR_NETWORK_POPUP
}

enum class SetPieceType {
    NONE,
    CORNER,
    FREE_KICK,
    PENALTY,
    GOAL_KICK
}

data class PitchFrameState(
    val screenState: ScreenState,
    val setPieceType: SetPieceType,
    val matchMinute: Int,
    val homeGoals: Int,
    val awayGoals: Int,
    val ballX: Float,
    val ballY: Float,
    val ballVelocityX: Float,
    val ballDetected: Boolean,
    val playerX: Float,
    val playerY: Float,
    val hasBall: Boolean,
    val nearestOpponentDist: Float,
    val oppCarrierX: Float,
    val oppCarrierY: Float,
    val oppThreatForwardX: Float,
    val oppThreatForwardY: Float,
    val oppAttackPressure: Int,
    val offsideLineX: Float,
    val openTeammateX: Float,
    val openTeammateY: Float,
    val hasOpenTeammate: Boolean,
    val staminaFatigueCount: Int,
    val injuryDetected: Boolean,
    val ocrTapX: Float,
    val ocrTapY: Float,
    val yoloActive: Boolean
)

class VisionAnalyzer(context: Context) {

    private val yoloDetector = YoloObjectDetector(context)
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val ocrBusy = AtomicBoolean(false)

    private var prevBallX = 0.5f
    private var lastOcrMs = 0L

    // Cached OCR results updated asynchronously without stalling frame rate
    @Volatile private var ocrMatchMinute = 0
    @Volatile private var ocrHomeGoals = 0
    @Volatile private var ocrAwayGoals = 0
    @Volatile private var ocrSetPiece = SetPieceType.NONE
    @Volatile private var ocrPopupDetected = false
    @Volatile private var ocrHalfTimeOrSubScreen = false
    @Volatile private var ocrTapX = -1f
    @Volatile private var ocrTapY = -1f

    private val gridCols = 28
    private val gridRows = 16

    fun analyze(bitmap: Bitmap): PitchFrameState {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val now = System.currentTimeMillis()
        if (now - lastOcrMs >= BotConfig.OCR_INTERVAL_MS && ocrBusy.compareAndSet(false, true)) {
            lastOcrMs = now
            runAsyncMlKitOcr(bitmap)
        }

        // Optional TFLite YOLOv8-nano pass when bundled
        val yoloBoxes = if (yoloDetector.isReady) yoloDetector.detect(bitmap) else emptyList()

        val cyanGrid = IntArray(gridCols * gridRows)
        val darkGrid = IntArray(gridCols * gridRows)
        val whiteGrid = IntArray(gridCols * gridRows)
        val oppGrid = IntArray(gridCols * gridRows)

        var greenPixels = 0
        var sampledPixels = 0
        var pinSumX = 0f
        var pinSumY = 0f
        var pinCount = 0

        // Mini-Pitch Radar tracking (nx in 0.42..0.58, ny in 0.65..0.92)
        var radarDeepestOppX = 0.85f
        var radarOpenAllyX = 0.68f
        var radarOpenAllyY = 0.50f
        var radarHasOpenAlly = false

        // Stamina bar fatigue / injury scanner (for Half-time / Team Management)
        var fatigueHits = 0
        var injuryHits = 0

        val hsv = FloatArray(3)
        val step = 3

        for (y in (h * 0.08).toInt() until (h * 0.94).toInt() step step) {
            val ny = y.toFloat() / h
            for (x in (w * 0.04).toInt() until (w * 0.96).toInt() step step) {
                val nx = x.toFloat() / w
                val pixel = pixels[y * w + x]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val valB = hsv[2]

                // A. Mini-Pitch Radar Parser (bottom-center vertical pitch)
                if (nx in 0.42f..0.58f && ny in 0.65f..0.92f) {
                    val pitchNormY = (nx - 0.42f) / 0.16f
                    val pitchNormX = 1f - ((ny - 0.65f) / 0.27f)
                    if (hue in BotConfig.ALLY_CYAN_HUE_MIN..BotConfig.ALLY_CYAN_HUE_MAX && sat >= 0.45f) {
                        if (pitchNormX > radarOpenAllyX && pitchNormX < 0.88f) {
                            radarOpenAllyX = pitchNormX
                            radarOpenAllyY = pitchNormY
                            radarHasOpenAlly = true
                        }
                    } else if (valB >= 0.85f && sat <= 0.22f && pitchNormX > 0.35f) {
                        if (pitchNormX > radarDeepestOppX) radarDeepestOppX = pitchNormX
                    }
                    continue
                }

                // Skip corner virtual touch controls
                if ((nx < 0.25f && ny > 0.52f) || (nx > 0.72f && ny > 0.50f)) continue

                // B. Scan red/yellow fatigue bars when on Half-Time / Squad screens
                if (ocrHalfTimeOrSubScreen && ny in 0.25f..0.80f) {
                    if ((hue <= 16f || hue >= 344f) && sat >= 0.65f && valB >= 0.60f) {
                        fatigueHits++
                        if (nx > 0.62f) injuryHits++
                    } else if (hue in 34f..58f && sat >= 0.65f && valB >= 0.65f) {
                        fatigueHits++
                    }
                }

                sampledPixels++
                val col = (nx * gridCols).toInt().coerceIn(0, gridCols - 1)
                val row = (ny * gridRows).toInt().coerceIn(0, gridRows - 1)
                val cellIdx = row * gridCols + col

                when {
                    hue in BotConfig.ACTIVE_PIN_HUE_MIN..BotConfig.ACTIVE_PIN_HUE_MAX &&
                        sat >= 0.58f && valB >= 0.64f -> {
                        pinSumX += nx
                        pinSumY += ny + 0.045f
                        pinCount++
                    }
                    hue in 66f..104f && sat >= 0.35f && valB in 0.28f..0.82f -> {
                        greenPixels++
                    }
                    hue in BotConfig.ALLY_CYAN_HUE_MIN..BotConfig.ALLY_CYAN_HUE_MAX &&
                        sat >= BotConfig.ALLY_CYAN_SAT_MIN && valB >= BotConfig.ALLY_CYAN_VAL_MIN -> {
                        cyanGrid[cellIdx]++
                    }
                    max(r, max(g, b)) <= BotConfig.ALLY_DARK_STRIPE_MAX_RGB -> {
                        darkGrid[cellIdx]++
                    }
                    valB >= BotConfig.BALL_MIN_VAL && sat <= BotConfig.BALL_MAX_SAT -> {
                        whiteGrid[cellIdx]++
                    }
                    sat >= 0.35f && valB >= 0.25f -> {
                        oppGrid[cellIdx]++
                    }
                }
            }
        }

        val grassRatio = if (sampledPixels > 0) greenPixels.toFloat() / sampledPixels else 0f
        val state = when {
            ocrPopupDetected -> ScreenState.AD_OR_NETWORK_POPUP
            ocrHalfTimeOrSubScreen && grassRatio < 0.28f -> ScreenState.HALF_TIME
            grassRatio > 0.33f -> ScreenState.IN_MATCH
            grassRatio > 0.12f -> ScreenState.REPLAY_OR_AD
            else -> ScreenState.REWARD_OR_MENU
        }

        var allySumX = 0f
        var allySumY = 0f
        var allyCells = 0
        var bestTeammateX = if (radarHasOpenAlly) radarOpenAllyX else 0.65f
        var bestTeammateY = if (radarHasOpenAlly) radarOpenAllyY else 0.50f

        var oppMinDist = 1.0f
        var oppThreatForwardX = 0.5f
        var oppThreatForwardY = 0.5f
        var oppCarrierX = 0.5f
        var oppCarrierY = 0.5f
        var oppAttackCells = 0

        var ballSumX = 0f
        var ballSumY = 0f
        var ballScoreBest = 0

        val refPx = if (pinCount > 2) pinSumX / pinCount else 0.45f
        val refPy = if (pinCount > 2) pinSumY / pinCount else 0.50f

        for (row in 0 until gridRows) {
            for (col in 0 until gridCols) {
                val idx = row * gridCols + col
                val cx = (col + 0.5f) / gridCols
                val cy = (row + 0.5f) / gridRows

                val cHits = cyanGrid[idx]
                val dHits = darkGrid[idx]
                val isHomeKitCell = (cHits >= 2 && (cHits + dHits) >= 4) || cHits >= 4

                if (isHomeKitCell) {
                    allySumX += cx
                    allySumY += cy
                    allyCells++
                    if (cx > refPx + 0.08f && cx < radarDeepestOppX) {
                        bestTeammateX = cx
                        bestTeammateY = cy
                    }
                } else if (oppGrid[idx] >= 4) {
                    if (cx < oppThreatForwardX) {
                        oppThreatForwardX = cx
                        oppThreatForwardY = cy
                    }
                    if (cx < 0.48f) oppAttackCells++
                    val dist = abs(cx - refPx) + abs(cy - refPy)
                    if (dist < oppMinDist) {
                        oppMinDist = dist
                        oppCarrierX = cx
                        oppCarrierY = cy
                    }
                }

                val wHits = whiteGrid[idx]
                if (wHits in 2..16) {
                    var whiteNeighbors = 0
                    if (col > 0 && whiteGrid[idx - 1] > 2) whiteNeighbors++
                    if (col < gridCols - 1 && whiteGrid[idx + 1] > 2) whiteNeighbors++
                    if (row > 0 && whiteGrid[idx - gridCols] > 2) whiteNeighbors++
                    if (row < gridRows - 1 && whiteGrid[idx + gridCols] > 2) whiteNeighbors++

                    if (whiteNeighbors <= 2 && wHits > ballScoreBest) {
                        ballScoreBest = wHits
                        ballSumX = cx
                        ballSumY = cy
                    }
                }
            }
        }

        // Fuse YOLOv8-nano ball detection if model is active
        val yoloBall = yoloBoxes.firstOrNull { it.classId == 0 }
        val ballDetected = yoloBall != null || ballScoreBest >= 2
        val bx = yoloBall?.centerX ?: if (ballDetected) ballSumX else 0.5f
        val by = yoloBall?.centerY ?: if (ballDetected) ballSumY else 0.5f
        val ballVelX = bx - prevBallX
        prevBallX = bx

        val px = when {
            pinCount > 2 -> pinSumX / pinCount
            allyCells > 0 -> allySumX / allyCells
            else -> 0.45f
        }
        val py = when {
            pinCount > 2 -> pinSumY / pinCount
            allyCells > 0 -> allySumY / allyCells
            else -> 0.5f
        }
        val hasBall = ballDetected && abs(bx - px) < 0.07f && abs(by - py) < 0.09f

        return PitchFrameState(
            screenState = state,
            setPieceType = if (state == ScreenState.IN_MATCH) ocrSetPiece else SetPieceType.NONE,
            matchMinute = ocrMatchMinute,
            homeGoals = ocrHomeGoals,
            awayGoals = ocrAwayGoals,
            ballX = bx,
            ballY = by,
            ballVelocityX = ballVelX,
            ballDetected = ballDetected,
            playerX = px,
            playerY = py,
            hasBall = hasBall,
            nearestOpponentDist = oppMinDist,
            oppCarrierX = oppCarrierX,
            oppCarrierY = oppCarrierY,
            oppThreatForwardX = oppThreatForwardX,
            oppThreatForwardY = oppThreatForwardY,
            oppAttackPressure = oppAttackCells.coerceAtMost(5),
            offsideLineX = radarDeepestOppX,
            openTeammateX = bestTeammateX.coerceIn(0.18f, 0.88f),
            openTeammateY = bestTeammateY.coerceIn(0.18f, 0.82f),
            hasOpenTeammate = allyCells >= 2 || radarHasOpenAlly,
            staminaFatigueCount = (fatigueHits / 18).coerceAtMost(11),
            injuryDetected = injuryHits > 24,
            ocrTapX = ocrTapX,
            ocrTapY = ocrTapY,
            yoloActive = yoloDetector.isReady
        )
    }

    private fun runAsyncMlKitOcr(source: Bitmap) {
        val copy = source.copy(Bitmap.Config.ARGB_8888, false)
        val w = copy.width.toFloat()
        val h = copy.height.toFloat()
        val inputImage = InputImage.fromBitmap(copy, 0)

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                var foundPopup = false
                var foundHalfTime = false
                var detectedSetPiece = SetPieceType.NONE
                var bestTapX = -1f
                var bestTapY = -1f

                val fullUpper = visionText.text.uppercase()
                val clockMatch = Regex("""\b(\d{1,2}):\d{2}\b""").find(fullUpper)
                if (clockMatch != null) {
                    ocrMatchMinute = clockMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 120) ?: ocrMatchMinute
                }
                val scoreMatch = Regex("""\b(\d)\s*[-:]\s*(\d)\b""").find(fullUpper)
                if (scoreMatch != null) {
                    ocrHomeGoals = scoreMatch.groupValues[1].toIntOrNull() ?: ocrHomeGoals
                    ocrAwayGoals = scoreMatch.groupValues[2].toIntOrNull() ?: ocrAwayGoals
                }

                when {
                    fullUpper.contains("CORNER") -> detectedSetPiece = SetPieceType.CORNER
                    fullUpper.contains("FREE KICK") -> detectedSetPiece = SetPieceType.FREE_KICK
                    fullUpper.contains("PENALTY") -> detectedSetPiece = SetPieceType.PENALTY
                    fullUpper.contains("GOAL KICK") -> detectedSetPiece = SetPieceType.GOAL_KICK
                }

                var bestPriority = -1
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.uppercase().trim()
                        val box = line.boundingBox ?: block.boundingBox ?: continue
                        val cx = box.centerX() / w
                        val cy = box.centerY() / h

                        val priority = when {
                            txt.contains("NO THANKS") || txt.contains("CLOSE") || txt.contains("RETRY") || txt.contains("CONNECTION") || txt.contains("DISMISS") -> {
                                foundPopup = true
                                100
                            }
                            txt.contains("HALF TIME") || txt.contains("TEAM MANAGEMENT") || txt.contains("SUBSTITUT") -> {
                                foundHalfTime = true
                                if (txt.contains("SUBSTITUT") || txt.contains("CONTINUE")) 85 else -1
                            }
                            txt.contains("KICK OFF") || txt.contains("NEXT MATCH") || txt.contains("PLAY MATCH") || txt == "PLAY" -> 95
                            txt.contains("CAREER") && cy > 0.25f -> 88
                            txt.contains("TAP TO CONTINUE") || txt.contains("CONTINUE") || txt.contains("CLAIM") || txt.contains("COLLECT") -> 75
                            txt == "NEXT" || txt == "OK" || txt.contains("SKIP") -> 65
                            else -> -1
                        }

                        if (priority > bestPriority) {
                            bestPriority = priority
                            bestTapX = cx
                            bestTapY = cy
                        }
                    }
                }

                ocrSetPiece = detectedSetPiece
                ocrPopupDetected = foundPopup
                ocrHalfTimeOrSubScreen = foundHalfTime
                ocrTapX = bestTapX
                ocrTapY = bestTapY
            }
            .addOnCompleteListener {
                copy.recycle()
                ocrBusy.set(false)
            }
    }

    fun close() {
        yoloDetector.close()
        textRecognizer.close()
    }
}
