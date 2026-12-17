package com.dls.autopilot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.BotAction
import com.dls.autopilot.engine.GameButton
import kotlin.math.hypot
import kotlin.random.Random

class DlsAccessibilityService : AccessibilityService() {

    companion object {
        var instance: DlsAccessibilityService? = null
        val isRunning: Boolean get() = instance != null
    }

    private var activeJoystickStroke: GestureDescription.StrokeDescription? = null
    private var lastStickX = 0f
    private var lastStickY = 0f
    private var lastButtonTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // VisionAnalyzer handles visual state & OCR directly via MediaProjection frames
    }

    override fun onInterrupt() {
        activeJoystickStroke = null
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun executeBotAction(action: BotAction) {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        when (action) {
            is BotAction.MenuTap -> {
                releaseJoystick(w, h)
                tapPoint(action.normX * w, action.normY * h, humanizedDuration(60L))
            }
            is BotAction.TacticToggle -> {
                tapPoint(action.normX * w, action.normY * h, humanizedDuration(55L))
            }
            is BotAction.CurvedSwipe -> {
                releaseJoystick(w, h)
                dispatchCurvedSwipe(
                    action.startX * w,
                    action.startY * h,
                    action.ctrlX * w,
                    action.ctrlY * h,
                    action.endX * w,
                    action.endY * h,
                    humanizedDuration(action.durationMs)
                )
            }
            is BotAction.WatchdogReset -> {
                releaseJoystick(w, h)
                if (action.useBackFallback) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else {
                    tapPoint(action.normX * w, action.normY * h, humanizedDuration(65L))
                }
            }
            is BotAction.MatchControl -> {
                val now = System.currentTimeMillis()
                val minGap = 225L + Random.nextLong(0L, 85L)
                val shouldPressBtn = action.button != GameButton.NONE && now - lastButtonTime > minGap
                if (shouldPressBtn) {
                    lastButtonTime = now
                    val (bx, by, dur) = when (action.button) {
                        GameButton.A_SHOOT -> Triple(BotConfig.BUTTON_A_X * w, BotConfig.BUTTON_A_Y * h, humanizedDuration(BotConfig.SHOT_HOLD_MS))
                        GameButton.B_PASS -> Triple(BotConfig.BUTTON_B_X * w, BotConfig.BUTTON_B_Y * h, humanizedDuration(BotConfig.PASS_HOLD_MS))
                        GameButton.C_LOB -> Triple(BotConfig.BUTTON_C_X * w, BotConfig.BUTTON_C_Y * h, humanizedDuration(105L))
                        GameButton.NONE -> Triple(0f, 0f, 0L)
                    }
                    // Dispatch joystick + A/B/C tap cleanly in a single multi-stroke gesture so joystick isn't cancelled
                    steerAndTapTogether(w, h, action.joyDx, action.joyDy, bx, by, dur)
                } else {
                    steerJoystickBezier360(w, h, action.joyDx, action.joyDy)
                }
            }
            BotAction.Idle -> releaseJoystick(w, h)
        }
    }

    private fun steerAndTapTogether(
        screenW: Float,
        screenH: Float,
        dx: Float,
        dy: Float,
        btnX: Float,
        btnY: Float,
        btnDur: Long
    ) {
        if (btnDur <= 0L) {
            steerJoystickBezier360(screenW, screenH, dx, dy)
            return
        }
        releaseJoystick(screenW, screenH)
        val cx = BotConfig.JOYSTICK_X * screenW
        val cy = BotConfig.JOYSTICK_Y * screenH
        val radius = BotConfig.JOYSTICK_RADIUS_RATIO * screenH
        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val targetX = cx + (dx / mag) * radius
        val targetY = cy + (dy / mag) * radius

        val joyPath = Path().apply {
            moveTo(cx, cy)
            lineTo(targetX, targetY)
        }
        val joyStroke = GestureDescription.StrokeDescription(joyPath, 0L, (btnDur + 30L).coerceAtLeast(110L), true)
        lastStickX = targetX
        lastStickY = targetY
        activeJoystickStroke = joyStroke

        val offsetX = Random.nextInt(-8, 9).toFloat()
        val offsetY = Random.nextInt(-8, 9).toFloat()
        val btnPath = Path().apply { moveTo(btnX + offsetX, btnY + offsetY) }
        val btnStroke = GestureDescription.StrokeDescription(btnPath, 0L, btnDur)

        dispatchGesture(
            GestureDescription.Builder().addStroke(joyStroke).addStroke(btnStroke).build(),
            null,
            null
        )
    }

    private fun humanizedDuration(baseMs: Long): Long {
        val jitter = Random.nextLong(-BotConfig.HUMANIZED_JITTER_MS, BotConfig.HUMANIZED_JITTER_MS + 1)
        return (baseMs + jitter).coerceAtLeast(35L)
    }

    private fun steerJoystickBezier360(screenW: Float, screenH: Float, dx: Float, dy: Float) {
        val cx = BotConfig.JOYSTICK_X * screenW
        val cy = BotConfig.JOYSTICK_Y * screenH
        val radius = BotConfig.JOYSTICK_RADIUS_RATIO * screenH

        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val jitterR = if (BotConfig.BEZIER_HUMANIZATION) Random.nextFloat() * 0.08f - 0.04f else 0f
        val targetX = cx + (dx / mag) * radius * (1f + jitterR)
        val targetY = cy + (dy / mag) * radius * (1f + jitterR)

        val path = Path()
        val prev = activeJoystickStroke
        val strokeDur = if (BotConfig.BEZIER_HUMANIZATION) Random.nextLong(95L, 140L) else 108L

        val nextStroke = if (prev == null) {
            path.moveTo(cx, cy)
            if (BotConfig.BEZIER_HUMANIZATION) {
                val midX = (cx + targetX) * 0.5f + (Random.nextFloat() - 0.5f) * 16f
                val midY = (cy + targetY) * 0.5f + (Random.nextFloat() - 0.5f) * 16f
                path.quadTo(midX, midY, targetX, targetY)
            } else {
                path.lineTo(targetX, targetY)
            }
            GestureDescription.StrokeDescription(path, 0L, strokeDur, true)
        } else {
            path.moveTo(lastStickX, lastStickY)
            if (BotConfig.BEZIER_HUMANIZATION) {
                val segDx = targetX - lastStickX
                val segDy = targetY - lastStickY
                val perpBias = (Random.nextFloat() - 0.5f) * 18f
                val len = hypot(segDx, segDy).coerceAtLeast(1f)
                val ctrlX = (lastStickX + targetX) * 0.5f + (-segDy / len) * perpBias
                val ctrlY = (lastStickY + targetY) * 0.5f + (segDx / len) * perpBias
                path.quadTo(ctrlX, ctrlY, targetX, targetY)
            } else {
                path.lineTo(targetX, targetY)
            }
            prev.continueStroke(path, 0L, strokeDur, true)
        }

        lastStickX = targetX
        lastStickY = targetY
        activeJoystickStroke = nextStroke
        dispatchGesture(GestureDescription.Builder().addStroke(nextStroke).build(), null, null)
    }

    private fun dispatchCurvedSwipe(
        sx: Float,
        sy: Float,
        cx: Float,
        cy: Float,
        ex: Float,
        ey: Float,
        durationMs: Long
    ) {
        val path = Path().apply {
            moveTo(sx, sy)
            quadTo(cx, cy, ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(140L, 420L))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun releaseJoystick(screenW: Float, screenH: Float) {
        val prev = activeJoystickStroke ?: return
        val path = Path().apply {
            moveTo(lastStickX, lastStickY)
            lineTo(BotConfig.JOYSTICK_X * screenW, BotConfig.JOYSTICK_Y * screenH)
        }
        val finalStroke = prev.continueStroke(path, 0L, 42L, false)
        activeJoystickStroke = null
        dispatchGesture(GestureDescription.Builder().addStroke(finalStroke).build(), null, null)
    }

    private fun tapPoint(x: Float, y: Float, durationMs: Long) {
        val offsetX = Random.nextInt(-9, 10).toFloat()
        val offsetY = Random.nextInt(-9, 10).toFloat()
        val path = Path().apply { moveTo(x + offsetX, y + offsetY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
