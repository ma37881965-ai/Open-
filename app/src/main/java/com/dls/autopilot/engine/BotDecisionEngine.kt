package com.dls.autopilot.engine

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.ScreenState
import com.dls.autopilot.vision.SetPieceType
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

enum class PlaystyleMode { TIKI_TAKA, COUNTER_ATTACK, HIGH_PRESS, SAFE_FARM }
enum class TacticalStance { DEFENSIVE, BALANCED, ATTACKING }
enum class GameButton { NONE, A_SHOOT, B_PASS, C_LOB }

sealed class BotAction {
    object Idle : BotAction()
    data class MenuTap(val normX: Float, val normY: Float) : BotAction()
    data class TacticToggle(val normX: Float, val normY: Float) : BotAction()
    data class CurvedSwipe(
        val startX: Float,
        val startY: Float,
        val ctrlX: Float,
        val ctrlY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long
    ) : BotAction()
    data class WatchdogReset(
        val normX: Float,
        val normY: Float,
        val useBackFallback: Boolean
    ) : BotAction()
    data class MatchControl(val joyDx: Float, val joyDy: Float, val button: GameButton) : BotAction()
}

class BotDecisionEngine {

    private var currentStance = TacticalStance.BALANCED
    private var lastTacticSwitchMs = 0L
    private var lastSetPieceMs = 0L
    private var lastSubTapMs = 0L
    private var lastMenuTapMs = 0L

    fun decide(frame: PitchFrameState): BotAction {
        val now = System.currentTimeMillis()

        // 0. Watchdog Ad / Network Pop-up Dismissal
        if (frame.screenState == ScreenState.AD_OR_NETWORK_POPUP) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            return BotAction.WatchdogReset(tapX, tapY, useBackFallback = false)
        }

        // 1. Half-Time / Pre-Match Auto-Substitution (Red/Yellow Stamina & Injury check)
        if (frame.screenState == ScreenState.HALF_TIME || frame.screenState == ScreenState.TEAM_MANAGEMENT) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            if (BotConfig.AUTO_SUBSTITUTION &&
                (frame.staminaFatigueCount > 0 || frame.injuryDetected) &&
                now - lastSubTapMs > 2800L
            ) {
                lastSubTapMs = now
                lastMenuTapMs = now
                val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.AUTO_SUB_ACTION_X
                val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.AUTO_SUB_ACTION_Y
                return BotAction.MenuTap(tapX, tapY)
            }
            lastMenuTapMs = now
            val resumeX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.NEXT_MATCH_X
            val resumeY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.NEXT_MATCH_Y
            return BotAction.MenuTap(resumeX, resumeY)
        }

        if (frame.screenState == ScreenState.REWARD_OR_MENU && BotConfig.AUTO_CLAIM_REWARDS) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.NEXT_MATCH_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.NEXT_MATCH_Y
            return BotAction.MenuTap(tapX, tapY)
        }

        if (frame.screenState == ScreenState.REPLAY_OR_AD && BotConfig.AUTO_SKIP_REPLAYS) {
            if (now - lastMenuTapMs < 1100L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            return BotAction.MenuTap(tapX, tapY)
        }

        // 2. Specialized Set-Piece Execution (Corners, Free-Kicks, Penalties, Goal Kicks)
        if (BotConfig.SET_PIECE_LOGIC_ENABLED &&
            frame.setPieceType != SetPieceType.NONE &&
            now - lastSetPieceMs > 1800L
        ) {
            lastSetPieceMs = now
            return decideSetPieceAction(frame)
        }

        // 3. Contextual Game-State Coaching (>= 75th Minute) + Counter-Attack Stance Engine
        val isLateGame = frame.matchMinute >= BotConfig.LATE_GAME_MINUTE
        val isLeadingLate = isLateGame && frame.homeGoals > frame.awayGoals
        val isTrailingOrTiedLate = isLateGame && frame.homeGoals <= frame.awayGoals

        val isCounterAttackThreat =
            !frame.hasBall &&
            ((frame.ballVelocityX < -0.025f && frame.ballX < 0.54f) ||
             (frame.oppAttackPressure >= 2 && frame.ballX < BotConfig.DEFENSIVE_RECOVERY_X))

        if (now - lastTacticSwitchMs > BotConfig.TACTIC_SWITCH_COOLDOWN_MS) {
            val targetStance = when {
                isLeadingLate || isCounterAttackThreat -> TacticalStance.DEFENSIVE
                isTrailingOrTiedLate -> TacticalStance.ATTACKING
                frame.hasBall && frame.playerX > 0.58f && currentStance == TacticalStance.DEFENSIVE -> TacticalStance.BALANCED
                else -> currentStance
            }
            if (targetStance != currentStance) {
                currentStance = targetStance
                lastTacticSwitchMs = now
                return BotAction.TacticToggle(BotConfig.TACTIC_TOGGLE_X, BotConfig.TACTIC_TOGGLE_Y)
            }
        }

        // 4. Attacking & Safe Possession (with >=75m Lead Protection & Offside Check)
        if (frame.hasBall) {
            if (frame.playerX < 0.34f && frame.nearestOpponentDist < 0.11f) {
                val safeClearAngle = atan2(frame.openTeammateY - frame.playerY, 0.85f - frame.playerX)
                val clearBtn = if (frame.playerX < 0.22f) GameButton.C_LOB else GameButton.B_PASS
                return BotAction.MatchControl(cos(safeClearAngle), sin(safeClearAngle), clearBtn)
            }

            // Late-game winning lock: prioritize safe high-percentage passes over risky runs
            if (isLeadingLate && frame.hasOpenTeammate && frame.playerX < 0.72f) {
                val safeAngle = atan2(frame.openTeammateY - frame.playerY, frame.openTeammateX - frame.playerX)
                return BotAction.MatchControl(cos(safeAngle), sin(safeAngle), GameButton.B_PASS)
            }

            val goalDist = hypot(0.92f - frame.playerX, 0.5f - frame.playerY)
            val shootThreshold = when {
                isTrailingOrTiedLate -> 0.36f
                BotConfig.ACTIVE_PLAYSTYLE == PlaystyleMode.SAFE_FARM -> 0.24f
                else -> 0.30f
            }

            if (goalDist < shootThreshold && frame.playerX > 0.58f) {
                val aimCornerY = if (frame.playerY < 0.5f) 0.55f else 0.45f
                val angle = atan2(aimCornerY - frame.playerY, 0.94f - frame.playerX)
                return BotAction.MatchControl(cos(angle), sin(angle), GameButton.A_SHOOT)
            }

            val teammateOnside = frame.openTeammateX <= frame.offsideLineX + 0.02f
            if (frame.nearestOpponentDist < 0.11f && frame.hasOpenTeammate && teammateOnside) {
                val angle = atan2(frame.openTeammateY - frame.playerY, frame.openTeammateX - frame.playerX)
                val btn = if (BotConfig.ACTIVE_PLAYSTYLE == PlaystyleMode.COUNTER_ATTACK) {
                    GameButton.C_LOB
                } else {
                    GameButton.B_PASS
                }
                return BotAction.MatchControl(cos(angle), sin(angle), btn)
            }

            val dribbleAngle = atan2(0.5f - frame.playerY, 0.88f - frame.playerX)
            return BotAction.MatchControl(cos(dribbleAngle), sin(dribbleAngle), GameButton.NONE)
        }

        // 5. Clean-Sheet Counter-Attack Defense & Passing-Lane Interception
        val distToBall = hypot(frame.ballX - frame.playerX, frame.ballY - frame.playerY)
        val isPlayerBehindPlay = frame.playerX > frame.ballX + 0.035f

        if (isPlayerBehindPlay && frame.ballX < 0.58f) {
            if (distToBall > 0.22f) {
                val recoveryX = (frame.ballX - 0.08f).coerceAtLeast(BotConfig.OUR_GOAL_X + 0.04f)
                val recoveryY = (frame.ballY + BotConfig.OUR_GOAL_Y) * 0.5f
                val recAngle = atan2(recoveryY - frame.playerY, recoveryX - frame.playerX)
                return BotAction.MatchControl(cos(recAngle), sin(recAngle), GameButton.C_LOB)
            }
            val goalSideX = (frame.ballX - 0.06f).coerceAtLeast(BotConfig.OUR_GOAL_X + 0.03f)
            val goalSideY = (frame.ballY * 0.65f) + (BotConfig.OUR_GOAL_Y * 0.35f)
            val recAngle = atan2(goalSideY - frame.playerY, goalSideX - frame.playerX)
            return BotAction.MatchControl(cos(recAngle), sin(recAngle), GameButton.NONE)
        }

        val hasDangerousRunner = frame.oppThreatForwardX < frame.ballX - 0.04f
        if (hasDangerousRunner && distToBall > 0.09f && frame.ballX < 0.52f) {
            val laneBlockX = (frame.ballX * 0.45f) + (frame.oppThreatForwardX * 0.55f)
            val laneBlockY = (frame.ballY * 0.45f) + (frame.oppThreatForwardY * 0.55f)
            val blockAngle = atan2(laneBlockY - frame.playerY, laneBlockX - frame.playerX)
            return BotAction.MatchControl(cos(blockAngle), sin(blockAngle), GameButton.NONE)
        }

        val angleToBall = atan2(frame.ballY - frame.playerY, frame.ballX - frame.playerX)
        val insideOurPenaltyBox = frame.ballX < 0.24f
        val pressUrgency = isTrailingOrTiedLate || isCounterAttackThreat
        val actionBtn = when {
            distToBall < 0.075f -> GameButton.B_PASS
            !insideOurPenaltyBox && distToBall < 0.11f && pressUrgency -> GameButton.A_SHOOT
            else -> GameButton.NONE
        }
        return BotAction.MatchControl(cos(angleToBall), sin(angleToBall), actionBtn)
    }

    private fun decideSetPieceAction(frame: PitchFrameState): BotAction {
        return when (frame.setPieceType) {
            SetPieceType.CORNER -> {
                val curlBias = if (frame.ballY < 0.5f) 0.12f else -0.12f
                BotAction.CurvedSwipe(
                    startX = 0.55f,
                    startY = 0.72f,
                    ctrlX = 0.66f,
                    ctrlY = (0.50f + curlBias).coerceIn(0.25f, 0.75f),
                    endX = 0.78f,
                    endY = 0.48f,
                    durationMs = 240L
                )
            }
            SetPieceType.FREE_KICK -> {
                val aimTopCorner = if (Random.nextBoolean()) 0.34f else 0.66f
                BotAction.CurvedSwipe(
                    startX = 0.52f,
                    startY = 0.70f,
                    ctrlX = 0.65f,
                    ctrlY = if (aimTopCorner < 0.5f) 0.58f else 0.42f,
                    endX = 0.79f,
                    endY = aimTopCorner,
                    durationMs = 210L
                )
            }
            SetPieceType.PENALTY -> {
                val cornerY = if (Random.nextBoolean()) 0.40f else 0.60f
                val aimAngle = atan2(cornerY - 0.50f, 0.45f)
                BotAction.MatchControl(cos(aimAngle), sin(aimAngle), GameButton.A_SHOOT)
            }
            SetPieceType.GOAL_KICK -> {
                BotAction.MatchControl(0.85f, if (Random.nextBoolean()) -0.35f else 0.35f, GameButton.C_LOB)
            }
            SetPieceType.NONE -> BotAction.Idle
        }
    }
}
