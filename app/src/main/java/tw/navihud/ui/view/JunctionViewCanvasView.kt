package tw.navihud.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import tw.navihud.data.model.JunctionTemplateType
import tw.navihud.data.model.JunctionViewState
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.engine.DrivingSanityGuard
import kotlin.math.atan2

/**
 * 條件式彈出「路口放大視窗 (Junction View)」三合一程式化向量繪製引擎 (`JunctionViewCanvasView`)
 *
 * 精準對標使用者提供的 3 種高德 / 導航王經典放大視窗：
 * 1. `CROSSROAD_TOP_DOWN` (images_22 / 25)：俯視十字路口幾何、雙黃線、斑馬線、每線道白色地面箭頭、
 *    粗黃色帶黑邊大彎箭頭 + 底部高德藍底多車道指示牌。
 * 2. `HIGHWAY_EXIT_3D` (images_21)：3D 透視高架主線與護欄、右側(或左側)弧形下匝道、V 型槽化線島頭、
 *    亮黃色弧形大箭頭滑入出口匝道 + 底部高德藍底多車道指示牌。
 * 3. `TW_BRIDGE_SIGNBOARD_3D` (images_26 台灣導航王新生高架風格)：上方綠底白字高速公路/高架分流看板
 *    (`↑ 中山北路三段 | 新生高架道路 ↑`)，下方 3D 透視路面將目標車道塗成亮翡翠綠並印上直排路名＋大橘色箭頭，
 *    清楚區分「上高架橋」與「走平面/他向車道」。
 */
class JunctionViewCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var state: JunctionViewState = JunctionViewState()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
    }
    private val path = Path()
    private val rectF = RectF()

    fun updateState(newState: JunctionViewState) {
        this.state = newState
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 圓角裁切外框 (全螢幕 HUD/AR 亦維持俐落裁切)
        val cornerR = if (state.crossViewMode == tw.navihud.data.model.CrossViewMode.HUD ||
            state.crossViewMode == tw.navihud.data.model.CrossViewMode.AR) dp(10f) else dp(14f)
        path.reset()
        rectF.set(0f, 0f, w, h)
        path.addRoundRect(rectF, cornerR, cornerR, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)

        val svBitmap = state.streetViewBitmap
        val isRenderingStreetView = canRenderStreetViewSafely(svBitmap)

        when (state.crossViewMode) {
            tw.navihud.data.model.CrossViewMode.HUD -> {
                drawHudOverlayMode(canvas, w, h)
            }
            tw.navihud.data.model.CrossViewMode.AR -> {
                drawArNavigationOverlay(canvas, w, h)
            }
            tw.navihud.data.model.CrossViewMode.LANE_3D -> {
                if (isHighwayOrRampContext()) {
                    drawHighwayExit3D(canvas, w, h)
                } else {
                    drawLaneLevel3DMode(canvas, w, h)
                }
                drawTopLeftSpeedCircle(canvas)
                drawDistanceProgressBar(canvas, w, h)
                drawDataSourceBadge(canvas, w, isStreetView = false)
            }
            tw.navihud.data.model.CrossViewMode.VECTOR_MODEL,
            tw.navihud.data.model.CrossViewMode.NONE -> {
                if (isRenderingStreetView && svBitmap != null) {
                    drawRealStreetViewJunction(canvas, w, h, svBitmap)
                } else {
                    when {
                        state.templateType == JunctionTemplateType.TW_BRIDGE_SIGNBOARD_3D ||
                            state.templateType == JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D ->
                            drawTaiwanBridgeSignboard3D(canvas, w, h)
                        state.templateType == JunctionTemplateType.ROUNDABOUT_TOP_DOWN ->
                            drawRoundaboutTopDown(canvas, w, h)
                        state.templateType == JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN ->
                            drawFiveWayStarTopDown(canvas, w, h)
                        state.realRoadPolylines.isNotEmpty() ->
                            drawRealOsmPolylineMiniMap(canvas, w, h)
                        isHighwayOrRampContext() ->
                            drawHighwayExit3D(canvas, w, h)
                        else ->
                            drawCrossroadTopDown(canvas, w, h)
                    }
                }
                drawTopLeftSpeedCircle(canvas)
                drawDistanceProgressBar(canvas, w, h)
                drawDataSourceBadge(canvas, w, isStreetView = isRenderingStreetView)
            }
        }

        canvas.restore()

        // 視窗外框 (AR 真實鏡頭透明疊加時弱化邊框)
        if (!(state.crossViewMode == tw.navihud.data.model.CrossViewMode.AR && state.isArCameraLive)) {
            strokePaint.color = if (state.crossViewMode == tw.navihud.data.model.CrossViewMode.HUD) {
                Color.parseColor("#FF1E293B")
            } else {
                Color.parseColor("#FF475569")
            }
            strokePaint.strokeWidth = dp(1.5f)
            strokePaint.pathEffect = null
            canvas.drawRoundRect(rectF, cornerR, cornerR, strokePaint)
        }
    }

    // =========================================================================
    // 模板 A：車規深色平面十字 / T 字路口放大圖（統一深藍灰柏油與立體路緣風格）
    // =========================================================================
    private fun drawCrossroadTopDown(canvas: Canvas, w: Float, h: Float) {
        // 1. 深海軍藍車規底色（與 3D 匝道視窗完全統一）
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val dir = state.primaryDirection
        val vRoadW = w * 0.36f
        val vLeft = (w - vRoadW) / 2f
        val vRight = vLeft + vRoadW
        val hTop = h * 0.26f
        val hBottom = h * 0.62f

        // 2. 深藍灰柏油十字路口主體 (#2A323D)
        fillPaint.color = Color.parseColor("#FF2A323D")
        canvas.drawRect(vLeft, 0f, vRight, h, fillPaint)
        canvas.drawRect(0f, hTop, w, hBottom, fillPaint)

        // 3. 道路立體水泥護緣白邊線
        strokePaint.color = Color.parseColor("#FFCBD5E1")
        strokePaint.strokeWidth = dp(2.4f)
        strokePaint.pathEffect = null
        canvas.drawLine(vLeft, 0f, vLeft, hTop, strokePaint)
        canvas.drawLine(vRight, 0f, vRight, hTop, strokePaint)
        canvas.drawLine(vLeft, hBottom, vLeft, h, strokePaint)
        canvas.drawLine(vRight, hBottom, vRight, h, strokePaint)
        canvas.drawLine(0f, hTop, vLeft, hTop, strokePaint)
        canvas.drawLine(vRight, hTop, w, hTop, strokePaint)
        canvas.drawLine(0f, hBottom, vLeft, hBottom, strokePaint)
        canvas.drawLine(vRight, hBottom, w, hBottom, strokePaint)

        // 4. 雙黃線中線（橫向道路與上方出口）
        strokePaint.color = Color.parseColor("#FFFACC15")
        strokePaint.strokeWidth = dp(2f)
        val hMidY = (hTop + hBottom) / 2f
        canvas.drawLine(0f, hMidY - dp(2.5f), vLeft - dp(14f), hMidY - dp(2.5f), strokePaint)
        canvas.drawLine(0f, hMidY + dp(2.5f), vLeft - dp(14f), hMidY + dp(2.5f), strokePaint)
        canvas.drawLine(vRight + dp(14f), hMidY - dp(2.5f), w, hMidY - dp(2.5f), strokePaint)
        canvas.drawLine(vRight + dp(14f), hMidY + dp(2.5f), w, hMidY + dp(2.5f), strokePaint)

        val vMidX = (vLeft + vRight) / 2f
        canvas.drawLine(vMidX - dp(2.5f), 0f, vMidX - dp(2.5f), hTop - dp(12f), strokePaint)
        canvas.drawLine(vMidX + dp(2.5f), 0f, vMidX + dp(2.5f), hTop - dp(12f), strokePaint)

        // 5. 白色斑馬線
        drawZebraCrosswalk(canvas, vLeft + dp(4f), hBottom + dp(2f), vRight - dp(4f), dp(9f), horizontal = true)
        drawZebraCrosswalk(canvas, vLeft + dp(4f), hTop - dp(11f), vRight - dp(4f), dp(9f), horizontal = true)

        // 6. 下方進場車道分隔白虛線與各車道地面白箭頭
        val laneCount = state.laneCount.coerceIn(2, 5)
        val laneW = vRoadW / laneCount
        strokePaint.color = Color.parseColor("#CCFFFFFF")
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(6f)), 0f)
        for (i in 1 until laneCount) {
            val lx = vLeft + i * laneW
            canvas.drawLine(lx, hBottom + dp(16f), lx, h, strokePaint)
        }
        strokePaint.pathEffect = null

        val laneDirs = state.laneDirections
        for (i in 0 until laneCount) {
            val cx = vLeft + (i + 0.5f) * laneW
            val laneDir = laneDirs.getOrElse(i) { ManeuverDirection.STRAIGHT }
            drawMiniPavementArrow(canvas, cx, hBottom + dp(26f), laneDir, dp(10f))
        }

        // 7. 繪製粗黃色帶黑邊大彎箭頭（從 DrivingSanityGuard 鎖定的合法車道出發，嚴禁跨道違規轉向）
        val primaryLaneIdx = state.trajectoryStartLaneIndex.coerceIn(0, laneCount - 1)
        val startX = vLeft + (primaryLaneIdx + 0.5f) * laneW
        val startY = h * 0.80f

        val (ctrlX, ctrlY, endX, endY) = when (dir) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT, ManeuverDirection.SLIGHT_LEFT ->
                Quad(startX, hMidY - dp(10f), w * 0.14f, hTop + (hBottom - hTop) * 0.28f)
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT, ManeuverDirection.SLIGHT_RIGHT ->
                Quad(startX, hMidY + dp(10f), w * 0.86f, hTop + (hBottom - hTop) * 0.72f)
            ManeuverDirection.U_TURN ->
                Quad(startX - dp(18f), hMidY, vLeft + laneW * 0.3f, h * 0.75f)
            else ->
                Quad(startX, hMidY, startX, h * 0.10f)
        }

        drawThickYellowGuidanceArrow(canvas, startX, startY, ctrlX, ctrlY, endX, endY)

        // 8. 路口停止線上方繪製紅綠燈號誌燈箱 + 路口名稱與距離 (依誠實分級顯示)
        if (state.trafficLight.isActive) {
            drawStopLineTrafficLightBadge(canvas, vRight, hTop, w)
        }

        // 9. 底部高德藍底多車道指示牌
        drawAmapBlueLaneStrip(canvas, w, h)
    }

    private fun drawStopLineTrafficLightBadge(canvas: Canvas, vRight: Float, hTop: Float, w: Float) {
        val tl = state.trafficLight
        val isRed = tl.currentPhase == tw.navihud.data.model.TrafficLightPhase.RED
        val isYellow = tl.currentPhase == tw.navihud.data.model.TrafficLightPhase.YELLOW
        val isGreen = tl.currentPhase == tw.navihud.data.model.TrafficLightPhase.GREEN
        val hasConcretePhase = isRed || isYellow || isGreen

        // 高架/快速道路出口匝道若無實際紅黃綠燈相，不顯示誤導性的「前方號誌路口」
        val isHighwayExitLike = state.primaryDirection == ManeuverDirection.EXIT_RIGHT ||
            state.primaryDirection == ManeuverDirection.EXIT_LEFT ||
            state.primaryDirection == ManeuverDirection.MERGE_RIGHT ||
            state.primaryDirection == ManeuverDirection.MERGE_LEFT ||
            state.junctionName.contains("出口") ||
            state.junctionName.contains("匝道") ||
            state.junctionName.contains("交流道") ||
            state.junctionName.contains("快速道")
        if (isHighwayExitLike && !hasConcretePhase) return

        val activeColor = when {
            isRed -> Color.parseColor("#FFFF5252")
            isYellow -> Color.parseColor("#FFFFCA28")
            isGreen -> Color.parseColor("#FF4ADE80")
            else -> Color.parseColor("#FF38BDF8")
        }

        val roadLabel = tl.intersectionName.ifBlank { state.junctionName }.ifBlank { "前方號誌路口" }.take(14)
        val distLabel = if (tl.distanceToLightMeters > 0) "${tl.distanceToLightMeters}m" else if (state.distanceMeters > 0) "${state.distanceMeters}m" else ""
        val caption = if (distLabel.isNotBlank()) "$roadLabel • $distLabel" else roadLabel
        val shortSource = when {
            tl.sourceLabel.contains("鏡頭") -> "鏡頭"
            tl.sourceLabel.contains("學習") || tl.sourceLabel.contains("校準") -> "學習"
            tl.sourceLabel.contains("推算") -> "推算"
            else -> tl.sourceLabel.take(4)
        }
        val timerText = when {
            tl.remainingSeconds > 0 && isRed -> "紅燈 ${tl.remainingSeconds}s $shortSource".trim()
            tl.remainingSeconds > 0 && isGreen -> "綠燈 ${tl.remainingSeconds}s $shortSource".trim()
            tl.remainingSeconds > 0 && isYellow -> "黃燈 ${tl.remainingSeconds}s".trim()
            isRed -> "紅燈 $shortSource".trim()
            isGreen -> "綠燈 $shortSource".trim()
            isYellow -> "黃燈 $shortSource".trim()
            else -> "前方號誌路口"
        }

        textPaint.textSize = dp(9.5f)
        textPaint.textAlign = Paint.Align.LEFT
        val textW = maxOf(textPaint.measureText(caption), textPaint.measureText(timerText))
        val boxW = dp(30f) + textW + dp(12f)
        val boxH = dp(30f)
        val boxLeft = (vRight + dp(6f)).coerceAtMost(w - boxW - dp(6f))
        val boxTop = (hTop - dp(4f)).coerceAtLeast(dp(32f))

        // 號誌外框卡片
        fillPaint.color = Color.parseColor("#E60D1526")
        rectF.set(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), fillPaint)
        strokePaint.color = activeColor
        strokePaint.strokeWidth = dp(1.4f)
        strokePaint.pathEffect = null
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), strokePaint)

        // 三燈直立小號誌箱
        val lampX = boxLeft + dp(12f)
        val lampR = dp(3.2f)
        fillPaint.color = if (isRed) Color.parseColor("#FFFF5252") else Color.parseColor("#44FF5252")
        canvas.drawCircle(lampX, boxTop + dp(7f), lampR, fillPaint)
        fillPaint.color = if (isYellow) Color.parseColor("#FFFFCA28") else Color.parseColor("#44FFCA28")
        canvas.drawCircle(lampX, boxTop + dp(15f), lampR, fillPaint)
        fillPaint.color = if (isGreen) Color.parseColor("#FF4ADE80") else Color.parseColor("#444ADE80")
        canvas.drawCircle(lampX, boxTop + dp(23f), lampR, fillPaint)

        // 倒數秒數與所屬路口名稱
        textPaint.color = activeColor
        textPaint.textSize = dp(10.5f)
        canvas.drawText(timerText, boxLeft + dp(22f), boxTop + dp(13f), textPaint)
        textPaint.color = Color.WHITE
        textPaint.textSize = dp(8.8f)
        canvas.drawText(caption, boxLeft + dp(22f), boxTop + dp(24.5f), textPaint)
    }

    // =========================================================================
    // 模板 B：高架橋 / 國道出口分流 3D 透視圖（對標模擬圖車規級高質感渲染）
    // =========================================================================
    private fun drawHighwayExit3D(canvas: Canvas, w: Float, h: Float) {
        // 1. 深海軍藍車規底色（與模擬圖一致的高對比深色背景）
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val isLeftExit = state.primaryDirection == ManeuverDirection.SLIGHT_LEFT ||
                state.primaryDirection == ManeuverDirection.EXIT_LEFT ||
                state.primaryDirection == ManeuverDirection.TURN_LEFT

        canvas.save()
        if (isLeftExit) {
            // 左側出口鏡像翻轉繪製，確保左右出口皆具備同等 3D 精緻度
            canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        }

        // 2. 遠端高架匝道橋墩與橋體底部陰影（3D 立體層次）
        fillPaint.color = Color.parseColor("#FF0F172A")
        val pierTopY = h * 0.44f
        canvas.drawRect(w * 0.78f, pierTopY, w * 0.82f, h * 0.64f, fillPaint)
        canvas.drawRect(w * 0.90f, pierTopY - dp(6f), w * 0.94f, h * 0.58f, fillPaint)

        // 匝道橋腹側深灰立體厚度
        path.reset()
        path.moveTo(w * 0.64f, h * 0.44f)
        path.cubicTo(w * 0.72f, h * 0.34f, w * 0.86f, h * 0.32f, w, h * 0.32f)
        path.lineTo(w, h * 0.44f)
        path.cubicTo(w * 0.86f, h * 0.44f, w * 0.74f, h * 0.46f, w * 0.68f, h * 0.56f)
        path.close()
        fillPaint.color = Color.parseColor("#FF334155")
        canvas.drawPath(path, fillPaint)

        // 3. 主線高架柏油路面（延伸至頂端地平線，自然透視收斂）
        val mainBotL = w * 0.08f
        val mainBotR = w * 0.68f
        val mainTopL = w * 0.38f
        val mainTopR = w * 0.54f

        path.reset()
        path.moveTo(mainBotL, h)
        path.lineTo(mainTopL, 0f)
        path.lineTo(mainTopR, 0f)
        path.lineTo(mainBotR, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF2E3A4D")
        canvas.drawPath(path, fillPaint)

        // 4. 右側平滑弧形高架下匝道柏油路面
        path.reset()
        path.moveTo(w * 0.56f, h)
        path.cubicTo(w * 0.58f, h * 0.58f, w * 0.66f, h * 0.24f, w, h * 0.20f)
        path.lineTo(w, h * 0.38f)
        path.cubicTo(w * 0.78f, h * 0.40f, w * 0.76f, h * 0.64f, w * 0.90f, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF2E3A4D")
        canvas.drawPath(path, fillPaint)

        // 5. 主線中央雙黃分隔線
        val midBotX = (mainBotL + mainBotR) * 0.50f
        val midTopX = (mainTopL + mainTopR) * 0.50f
        strokePaint.color = Color.parseColor("#FFEAB308")
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.pathEffect = null
        canvas.drawLine(midBotX - dp(3f), h, midTopX - dp(1f), 0f, strokePaint)
        canvas.drawLine(midBotX + dp(3f), h, midTopX + dp(1f), 0f, strokePaint)

        // 6. 主線車道白虛線
        strokePaint.color = Color.parseColor("#CCFFFFFF")
        strokePaint.strokeWidth = dp(1.4f)
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(7f)), 0f)
        for (frac in floatArrayOf(0.25f, 0.75f)) {
            val bx = mainBotL + (mainBotR - mainBotL) * frac
            val tx = mainTopL + (mainTopR - mainTopL) * frac
            canvas.drawLine(bx, h, tx, 0f, strokePaint)
        }
        // 匝道中央白虛線
        path.reset()
        path.moveTo(w * 0.73f, h)
        path.cubicTo(w * 0.68f, h * 0.62f, w * 0.73f, h * 0.32f, w, h * 0.29f)
        canvas.drawPath(path, strokePaint)
        strokePaint.pathEffect = null

        // 7. V 型槽化線分流島頭 + 橘黃防撞桶
        val goreTopX = w * 0.62f
        val goreTopY = h * 0.34f
        val goreBotL = w * 0.58f
        val goreBotR = w * 0.65f
        val goreBotY = h * 0.54f
        fillPaint.color = Color.parseColor("#FF1E293B")
        path.reset()
        path.moveTo(goreTopX, goreTopY)
        path.lineTo(goreBotL, goreBotY)
        path.lineTo(goreBotR, goreBotY)
        path.close()
        canvas.drawPath(path, fillPaint)

        strokePaint.color = Color.parseColor("#DDFFFFFF")
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawLine(goreTopX, goreTopY, goreBotL, goreBotY, strokePaint)
        canvas.drawLine(goreTopX, goreTopY, goreBotR, goreBotY, strokePaint)
        // 槽化斜紋
        for (step in 1..4) {
            val t = step / 5f
            val y = goreTopY + (goreBotY - goreTopY) * t
            val lx = goreTopX + (goreBotL - goreTopX) * t
            val rx = goreTopX + (goreBotR - goreTopX) * t
            canvas.drawLine(lx, y, rx, y - dp(3f), strokePaint)
        }
        // 島頭橘黃防撞桶
        fillPaint.color = Color.parseColor("#FFF59E0B")
        rectF.set(goreTopX - dp(3.5f), goreTopY - dp(7f), goreTopX + dp(3.5f), goreTopY + dp(2f))
        canvas.drawRoundRect(rectF, dp(2f), dp(2f), fillPaint)

        // 8. 3D 立體水泥護欄（主線左側 + 匝道內外雙側護欄）
        // 主線左側立體護欄
        path.reset()
        path.moveTo(mainBotL - dp(14f), h)
        path.lineTo(mainTopL - dp(5f), 0f)
        path.lineTo(mainTopL, 0f)
        path.lineTo(mainBotL, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF94A3B8")
        canvas.drawPath(path, fillPaint)
        strokePaint.color = Color.parseColor("#FFE2E8F0")
        strokePaint.strokeWidth = dp(2f)
        canvas.drawLine(mainBotL, h, mainTopL, 0f, strokePaint)
        canvas.drawLine(mainBotL - dp(14f), h, mainTopL - dp(5f), 0f, strokePaint)

        // 匝道外側弧形護欄
        strokePaint.color = Color.parseColor("#FF94A3B8")
        strokePaint.strokeWidth = dp(7f)
        path.reset()
        path.moveTo(w * 0.90f, h)
        path.cubicTo(w * 0.76f, h * 0.64f, w * 0.78f, h * 0.40f, w, h * 0.38f)
        canvas.drawPath(path, strokePaint)
        strokePaint.color = Color.parseColor("#FFE2E8F0")
        strokePaint.strokeWidth = dp(2f)
        canvas.drawPath(path, strokePaint)

        // 匝道內側（靠主線）弧形護欄
        strokePaint.color = Color.parseColor("#FFCBD5E1")
        strokePaint.strokeWidth = dp(2.4f)
        path.reset()
        path.moveTo(goreTopX, goreTopY)
        path.cubicTo(w * 0.70f, h * 0.24f, w * 0.84f, h * 0.20f, w, h * 0.20f)
        canvas.drawPath(path, strokePaint)
        canvas.drawLine(mainTopR, 0f, goreTopX, goreTopY, strokePaint)

        // 9. 亮黃色粗指引箭頭（平滑滑入弧形出口匝道，對標模擬圖）
        if (state.primaryDirection == ManeuverDirection.STRAIGHT || state.primaryDirection == ManeuverDirection.UNKNOWN) {
            drawThickYellowGuidanceArrow(
                canvas = canvas,
                x0 = w * 0.42f,
                y0 = h * 0.92f,
                x1 = w * 0.45f,
                y1 = h * 0.50f,
                x2 = w * 0.47f,
                y2 = h * 0.14f
            )
        } else {
            drawThickYellowGuidanceArrow(
                canvas = canvas,
                x0 = w * 0.70f,
                y0 = h * 0.96f,
                x1 = w * 0.63f,
                y1 = h * 0.50f,
                x2 = w * 0.80f,
                y2 = h * 0.31f
            )
        }

        canvas.restore()
    }

    // =========================================================================
    // 模板 C：台灣高架／平面分流看板 3D 透視圖（統一深海軍藍車規風格，零遮擋門架看板）
    // =========================================================================
    private fun drawTaiwanBridgeSignboard3D(canvas: Canvas, w: Float, h: Float) {
        // 1. 深海軍藍車規底色
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val horizonY = h * 0.30f
        val topRoadLeft = w * 0.28f
        val topRoadRight = w * 0.72f
        val botRoadLeft = w * 0.08f
        val botRoadRight = w * 0.92f

        // 2. 兩側立體水泥護欄外框
        path.reset()
        path.moveTo(botRoadLeft - dp(12f), h)
        path.lineTo(topRoadLeft - dp(5f), horizonY)
        path.lineTo(topRoadRight + dp(5f), horizonY)
        path.lineTo(botRoadRight + dp(12f), h)
        path.close()
        fillPaint.color = Color.parseColor("#FF94A3B8")
        canvas.drawPath(path, fillPaint)

        // 3. 深藍灰柏油主路面 (#2A323D)
        path.reset()
        path.moveTo(botRoadLeft, h)
        path.lineTo(topRoadLeft, horizonY)
        path.lineTo(topRoadRight, horizonY)
        path.lineTo(botRoadRight, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF2A323D")
        canvas.drawPath(path, fillPaint)

        // 4. 繪製多車道透視分隔線與目標車道微光
        val laneCount = state.laneCount.coerceIn(3, 5)
        val recIdx = state.recommendedLaneIndices.firstOrNull()?.coerceIn(0, laneCount - 1)
            ?: if (state.takeInnerElevated) 0 else (laneCount - 1)

        for (i in 0 until laneCount) {
            val f0 = i.toFloat() / laneCount
            val f1 = (i + 1).toFloat() / laneCount
            val bL = botRoadLeft + (botRoadRight - botRoadLeft) * f0
            val bR = botRoadLeft + (botRoadRight - botRoadLeft) * f1
            val tL = topRoadLeft + (topRoadRight - topRoadLeft) * f0
            val tR = topRoadLeft + (topRoadRight - topRoadLeft) * f1

            val isTarget = state.recommendedLaneIndices.contains(i) || i == recIdx
            if (isTarget) {
                path.reset()
                path.moveTo(bL + dp(2f), h)
                path.lineTo(tL + dp(1f), horizonY)
                path.lineTo(tR - dp(1f), horizonY)
                path.lineTo(bR - dp(2f), h)
                path.close()
                fillPaint.shader = LinearGradient(
                    0f, h, 0f, horizonY,
                    Color.parseColor("#5510B981"),
                    Color.parseColor("#2238BDF8"),
                    Shader.TileMode.CLAMP
                )
                canvas.drawPath(path, fillPaint)
                fillPaint.shader = null
            }

            if (i > 0) {
                val isSplitDivider = (i == laneCount / 2)
                if (isSplitDivider) {
                    // 高架／平面分流雙實線
                    strokePaint.color = Color.parseColor("#FFEAB308")
                    strokePaint.strokeWidth = dp(1.6f)
                    strokePaint.pathEffect = null
                    canvas.drawLine(bL - dp(2f), h, tL - dp(1f), horizonY, strokePaint)
                    canvas.drawLine(bL + dp(2f), h, tL + dp(1f), horizonY, strokePaint)
                } else {
                    strokePaint.color = Color.parseColor("#CCFFFFFF")
                    strokePaint.strokeWidth = dp(1.4f)
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(7f)), 0f)
                    canvas.drawLine(bL, h, tL, horizonY, strokePaint)
                    strokePaint.pathEffect = null
                }
            }
        }

        // 左右白邊線
        strokePaint.color = Color.parseColor("#FFE2E8F0")
        strokePaint.strokeWidth = dp(2f)
        strokePaint.pathEffect = null
        canvas.drawLine(botRoadLeft, h, topRoadLeft, horizonY, strokePaint)
        canvas.drawLine(botRoadRight, h, topRoadRight, horizonY, strokePaint)

        // 5. 門架式雙欄分流看板（精準內縮於左上車速圓環與右上標籤之間，絕不重疊）
        val signLeft = dp(74f)
        val signRight = (w - dp(98f)).coerceAtLeast(signLeft + dp(120f))
        val signTop = dp(10f)
        val signBottom = dp(46f)
        val signMidX = (signLeft + signRight) * 0.5f

        // 門架支柱陰影線
        strokePaint.color = Color.parseColor("#FF64748B")
        strokePaint.strokeWidth = dp(2f)
        canvas.drawLine(signLeft + dp(14f), signBottom, signLeft + dp(14f), horizonY + dp(8f), strokePaint)
        canvas.drawLine(signRight - dp(14f), signBottom, signRight - dp(14f), horizonY + dp(8f), strokePaint)

        // 深綠車規高速公路看板卡片
        rectF.set(signLeft, signTop, signRight, signBottom)
        fillPaint.color = Color.parseColor("#FF14532D")
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), fillPaint)
        strokePaint.color = Color.parseColor("#CCFFFFFF")
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), strokePaint)
        canvas.drawLine(signMidX, signTop + dp(5f), signMidX, signBottom - dp(5f), strokePaint)

        val leftLabel = state.leftSignText.ifBlank { "平面道路" }.take(6)
        val rightLabel = state.rightSignText.ifBlank { state.bridgeLaneLabel.ifBlank { "高架道路" } }.take(6)
        textPaint.color = Color.WHITE
        textPaint.textSize = dp(10.5f)
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("↑ $leftLabel", (signLeft + signMidX) * 0.5f, signTop + dp(22f), textPaint)
        canvas.drawText("$rightLabel ↑", (signMidX + signRight) * 0.5f, signTop + dp(22f), textPaint)

        // 6. 統一琥珀黃發光 3D 貼地箭頭（從推薦車道指向目標分流方向）
        val sf = (recIdx + 0.5f) / laneCount.toFloat()
        val startX = botRoadLeft + (botRoadRight - botRoadLeft) * sf
        val endX = topRoadLeft + (topRoadRight - topRoadLeft) * sf
        drawThickYellowGuidanceArrow(
            canvas = canvas,
            x0 = startX,
            y0 = h * 0.90f,
            x1 = (startX + endX) * 0.5f,
            y1 = h * 0.62f,
            x2 = endX,
            y2 = horizonY + dp(16f)
        )
    }

    // =========================================================================
    // 共用向量輔助元件
    // =========================================================================

    private fun drawThickYellowGuidanceArrow(
        canvas: Canvas,
        x0: Float, y0: Float,
        x1: Float, y1: Float,
        x2: Float, y2: Float
    ) {
        path.reset()
        path.moveTo(x0, y0)
        path.quadTo(x1, y1, x2, y2)

        // 柔和琥珀黃外發光暈 (3D 貼地發光感)
        strokePaint.shader = null
        strokePaint.color = Color.parseColor("#44F59E0B")
        strokePaint.strokeWidth = dp(17f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.pathEffect = null
        canvas.drawPath(path, strokePaint)

        // 深色外描邊
        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(12.5f)
        canvas.drawPath(path, strokePaint)

        // 琥珀黃 3D 漸層粗箭身 (#FDE047 -> #F59E0B)
        strokePaint.shader = LinearGradient(
            x0, y0, x2, y2,
            Color.parseColor("#FFFDE047"),
            Color.parseColor("#FFF59E0B"),
            Shader.TileMode.CLAMP
        )
        strokePaint.color = Color.parseColor("#FFFACC15")
        strokePaint.strokeWidth = dp(8.8f)
        canvas.drawPath(path, strokePaint)
        strokePaint.shader = null

        // 箭頭端點三角形
        val tx = x2 - x1
        val ty = y2 - y1
        val angleDeg = Math.toDegrees(atan2(ty.toDouble(), tx.toDouble())).toFloat()
        canvas.save()
        canvas.translate(x2, y2)
        canvas.rotate(angleDeg)
        path.reset()
        path.moveTo(dp(11.5f), 0f)
        path.lineTo(-dp(6f), -dp(9.8f))
        path.lineTo(-dp(6f), dp(9.8f))
        path.close()
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#FFFACC15")
        canvas.drawPath(path, fillPaint)
        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(1.8f)
        canvas.drawPath(path, strokePaint)
        canvas.restore()
    }

    private fun drawOrange3dArrowhead(canvas: Canvas, cx: Float, cy: Float) {
        path.reset()
        path.moveTo(cx, cy - dp(12f))
        path.lineTo(cx - dp(11f), cy + dp(8f))
        path.lineTo(cx, cy + dp(3f))
        path.lineTo(cx + dp(11f), cy + dp(8f))
        path.close()
        fillPaint.color = Color.parseColor("#FFFF9800")
        canvas.drawPath(path, fillPaint)
        strokePaint.color = Color.parseColor("#FF7C2D12")
        strokePaint.strokeWidth = dp(1.5f)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawAmapBlueLaneStrip(canvas: Canvas, w: Float, h: Float) {
        // 車道指示牌已統一整合至頂部深色導航卡片下半層，3D 路口視窗保持純淨不再繪製底部遮擋藍牌
    }

    private fun drawLaneStripArrowIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        dir: ManeuverDirection,
        isRecommended: Boolean
    ) {
        val symbol = when (dir) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
        textPaint.textSize = dp(20f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = if (isRecommended) Color.WHITE else Color.parseColor("#70CBD5E1")
        canvas.drawText(symbol, cx, cy + dp(7f), textPaint)
    }

    private fun drawMiniPavementArrow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        dir: ManeuverDirection,
        size: Float
    ) {
        val symbol = when (dir) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
        textPaint.textSize = size * 1.4f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.parseColor("#DDFFFFFF")
        canvas.drawText(symbol, cx, cy + size * 0.45f, textPaint)
    }

    private fun drawZebraCrosswalk(
        canvas: Canvas,
        startX: Float,
        startY: Float,
        endX: Float,
        thickness: Float,
        horizontal: Boolean
    ) {
        fillPaint.color = Color.parseColor("#DDFFFFFF")
        if (horizontal) {
            val stripeW = dp(6f)
            val gap = dp(6f)
            var x = startX
            while (x + stripeW <= endX) {
                canvas.drawRect(x, startY, x + stripeW, startY + thickness, fillPaint)
                x += stripeW + gap
            }
        }
    }

    // =========================================================================
    // 模板 D：深色車規 3D 圓環多出口實景圖（支援第 1~5 出口逆時針繞環發光軌跡）
    // =========================================================================
    private fun drawRoundaboutTopDown(canvas: Canvas, w: Float, h: Float) {
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val cx = w * 0.50f
        val cy = h * 0.48f
        val outerR = minOf(w, h) * 0.34f
        val innerR = outerR * 0.48f
        val armWidth = dp(28f)
        val armAnglesDeg = floatArrayOf(90f, 15f, -45f, -90f, -150f, 180f)

        // 1. 外層水泥護緣白邊
        strokePaint.color = Color.parseColor("#FF94A3B8")
        strokePaint.strokeWidth = armWidth + dp(4.5f)
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.pathEffect = null
        for (deg in armAnglesDeg) {
            val rad = Math.toRadians(deg.toDouble())
            val ex = cx + (maxOf(w, h) * 0.65f) * kotlin.math.cos(rad).toFloat()
            val ey = cy + (maxOf(w, h) * 0.65f) * kotlin.math.sin(rad).toFloat()
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }
        fillPaint.color = Color.parseColor("#FF94A3B8")
        canvas.drawCircle(cx, cy, outerR + dp(2.5f), fillPaint)

        // 2. 深藍灰柏油放射臂與主環道 (#2A323D)
        strokePaint.color = Color.parseColor("#FF2A323D")
        strokePaint.strokeWidth = armWidth
        for (deg in armAnglesDeg) {
            val rad = Math.toRadians(deg.toDouble())
            val ex = cx + (maxOf(w, h) * 0.65f) * kotlin.math.cos(rad).toFloat()
            val ey = cy + (maxOf(w, h) * 0.65f) * kotlin.math.sin(rad).toFloat()
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }
        fillPaint.color = Color.parseColor("#FF2A323D")
        canvas.drawCircle(cx, cy, outerR, fillPaint)

        // 3. 環內柔和白虛線分隔雙車道
        strokePaint.color = Color.parseColor("#BBFFFFFF")
        strokePaint.strokeWidth = dp(1.4f)
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(7f), dp(6f)), 0f)
        canvas.drawCircle(cx, cy, (outerR + innerR) * 0.5f, strokePaint)
        strokePaint.pathEffect = null

        // 4. 立體深石板中央安全島（帶護緣邊框）
        fillPaint.color = Color.parseColor("#FF1E293B")
        canvas.drawCircle(cx, cy, innerR, fillPaint)
        strokePaint.color = Color.parseColor("#FFCBD5E1")
        strokePaint.strokeWidth = dp(2.2f)
        canvas.drawCircle(cx, cy, innerR, strokePaint)

        // 5. 琥珀黃發光 3D 逆時針繞環箭頭
        val exitNum = state.roundaboutExitNumber.coerceIn(1, 5)
        val exitAngleDeg = when (exitNum) {
            1 -> 15f
            2 -> -45f
            3 -> -90f
            4 -> -150f
            else -> 180f
        }
        val trackR = (outerR + innerR) * 0.52f
        val entryX = cx + dp(4f)
        val entryY = h * 0.90f
        val exitRad = Math.toRadians(exitAngleDeg.toDouble())
        val exitEndX = cx + (outerR + dp(28f)) * kotlin.math.cos(exitRad).toFloat()
        val exitEndY = cy + (outerR + dp(28f)) * kotlin.math.sin(exitRad).toFloat()

        val sweepDeg = when (exitNum) {
            1 -> -75f
            2 -> -135f
            3 -> -180f
            4 -> -240f
            else -> -270f
        }
        path.reset()
        path.moveTo(entryX, entryY)
        path.lineTo(entryX, cy + trackR)
        rectF.set(cx - trackR, cy - trackR, cx + trackR, cy + trackR)
        path.arcTo(rectF, 90f, sweepDeg, false)
        path.lineTo(exitEndX, exitEndY)

        strokePaint.color = Color.parseColor("#44F59E0B")
        strokePaint.strokeWidth = dp(16f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(path, strokePaint)

        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(11.5f)
        canvas.drawPath(path, strokePaint)

        strokePaint.color = Color.parseColor("#FFFACC15")
        strokePaint.strokeWidth = dp(7.8f)
        canvas.drawPath(path, strokePaint)

        canvas.save()
        canvas.translate(exitEndX, exitEndY)
        canvas.rotate(exitAngleDeg)
        path.reset()
        path.moveTo(dp(11f), 0f)
        path.lineTo(-dp(6f), -dp(9f))
        path.lineTo(-dp(6f), dp(9f))
        path.close()
        fillPaint.color = Color.parseColor("#FFFACC15")
        canvas.drawPath(path, fillPaint)
        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(1.8f)
        canvas.drawPath(path, strokePaint)
        canvas.restore()

        textPaint.color = Color.WHITE
        textPaint.textSize = dp(11f)
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("第${exitNum}出口", cx, cy + dp(4f), textPaint)
    }

    // =========================================================================
    // 模板 E：深色車規 3D 五岔／多岔星狀複雜路口（9 / 10-11 / 12 / 1-2 / 3 點鐘方向）
    // =========================================================================
    private fun drawFiveWayStarTopDown(canvas: Canvas, w: Float, h: Float) {
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        val cx = w * 0.50f
        val cy = h * 0.54f
        val armW = dp(30f)

        val armSpecs = listOf(
            9 to 180f,
            10 to -142f,
            12 to -90f,
            2 to -38f,
            3 to 0f
        )

        // 1. 水泥護緣外框
        strokePaint.color = Color.parseColor("#FF94A3B8")
        strokePaint.strokeWidth = armW + dp(4.5f)
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.pathEffect = null
        canvas.drawLine(cx, h, cx, cy, strokePaint)
        for ((_, deg) in armSpecs) {
            val rad = Math.toRadians(deg.toDouble())
            val ex = cx + maxOf(w, h) * 0.62f * kotlin.math.cos(rad).toFloat()
            val ey = cy + maxOf(w, h) * 0.62f * kotlin.math.sin(rad).toFloat()
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }
        fillPaint.color = Color.parseColor("#FF94A3B8")
        canvas.drawCircle(cx, cy, armW * 0.72f + dp(2f), fillPaint)

        // 2. 深藍灰柏油路面 (#2A323D)
        strokePaint.color = Color.parseColor("#FF2A323D")
        strokePaint.strokeWidth = armW
        canvas.drawLine(cx, h, cx, cy, strokePaint)
        for ((_, deg) in armSpecs) {
            val rad = Math.toRadians(deg.toDouble())
            val ex = cx + maxOf(w, h) * 0.62f * kotlin.math.cos(rad).toFloat()
            val ey = cy + maxOf(w, h) * 0.62f * kotlin.math.sin(rad).toFloat()
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }
        fillPaint.color = Color.parseColor("#FF2A323D")
        canvas.drawCircle(cx, cy, armW * 0.70f, fillPaint)

        // 3. 進場雙黃中線
        strokePaint.color = Color.parseColor("#FFEAB308")
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawLine(cx - dp(2f), h, cx - dp(2f), cy + armW * 0.65f, strokePaint)
        canvas.drawLine(cx + dp(2f), h, cx + dp(2f), cy + armW * 0.65f, strokePaint)

        // 4. 目標鐘點方向對應角度 + 發光琥珀黃 3D 貼地箭頭
        val targetClock = state.targetClockHour
        val targetDeg = when (targetClock) {
            9 -> 180f
            10, 11 -> -142f
            1, 2 -> -38f
            3 -> 0f
            else -> -90f
        }
        val tRad = Math.toRadians(targetDeg.toDouble())
        val endX = cx + (minOf(w, h) * 0.42f) * kotlin.math.cos(tRad).toFloat()
        val endY = cy + (minOf(w, h) * 0.42f) * kotlin.math.sin(tRad).toFloat()

        drawThickYellowGuidanceArrow(
            canvas = canvas,
            x0 = cx,
            y0 = h * 0.90f,
            x1 = cx,
            y1 = cy,
            x2 = endX,
            y2 = endY
        )
    }

    // =========================================================================
    // 模板 F：台灣內外高架／平面快慢分離雙層 3D 實景圖
    // =========================================================================
    private fun drawInnerOuterElevatedSplit3D(canvas: Canvas, w: Float, h: Float) {
        // 1. 天空與城市遠景
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.44f,
            Color.parseColor("#FF38BDF8"),
            Color.parseColor("#FFE0F2FE"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h * 0.45f, fillPaint)
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#FF94A3B8")
        canvas.drawRect(0f, h * 0.44f, w, h, fillPaint)

        val horizonY = h * 0.36f
        val takeInner = state.takeInnerElevated

        // 2. 左側「內側高架橋」向上抬升透視橋面 + 混凝土護欄陰影
        path.reset()
        path.moveTo(w * 0.08f, h)
        path.lineTo(w * 0.30f, horizonY - dp(12f))
        path.lineTo(w * 0.48f, horizonY - dp(12f))
        path.lineTo(w * 0.46f, h)
        path.close()
        fillPaint.color = if (takeInner) Color.parseColor("#FF065F46") else Color.parseColor("#FF1E293B")
        canvas.drawPath(path, fillPaint)

        // 高架橋立體側牆與橋墩陰影
        path.reset()
        path.moveTo(w * 0.48f, horizonY - dp(12f))
        path.lineTo(w * 0.51f, horizonY + dp(4f))
        path.lineTo(w * 0.50f, h)
        path.lineTo(w * 0.46f, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF64748B")
        canvas.drawPath(path, fillPaint)

        // 3. 右側「外側平面／慢車道」平行透視路面
        path.reset()
        path.moveTo(w * 0.52f, h)
        path.lineTo(w * 0.54f, horizonY + dp(4f))
        path.lineTo(w * 0.72f, horizonY + dp(4f))
        path.lineTo(w * 0.92f, h)
        path.close()
        fillPaint.color = if (!takeInner) Color.parseColor("#FF065F46") else Color.parseColor("#FF334155")
        canvas.drawPath(path, fillPaint)

        // 雙側白色護欄線
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp(2.5f)
        strokePaint.pathEffect = null
        canvas.drawLine(w * 0.08f, h, w * 0.30f, horizonY - dp(12f), strokePaint)
        canvas.drawLine(w * 0.46f, h, w * 0.48f, horizonY - dp(12f), strokePaint)
        canvas.drawLine(w * 0.52f, h, w * 0.54f, horizonY + dp(4f), strokePaint)
        canvas.drawLine(w * 0.92f, h, w * 0.72f, horizonY + dp(4f), strokePaint)

        // 4. 頂部雙欄實景分流看板（左：內側高架 / 右：外側平面）
        val signTop = dp(8f)
        val signH = dp(34f)
        // 左欄（綠底高架）
        rectF.set(w * 0.08f, signTop, w * 0.48f, signTop + signH)
        fillPaint.color = if (takeInner) Color.parseColor("#FF00A859") else Color.parseColor("#FF1E293B")
        canvas.drawRoundRect(rectF, dp(6f), dp(6f), fillPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawRoundRect(rectF, dp(6f), dp(6f), strokePaint)
        textPaint.color = Color.WHITE
        textPaint.textSize = dp(10.5f)
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(state.leftSignText.ifBlank { "內側高架" }.take(10), rectF.centerX(), rectF.centerY() + dp(4f), textPaint)

        // 右欄（藍底平面）
        rectF.set(w * 0.52f, signTop, w * 0.92f, signTop + signH)
        fillPaint.color = if (!takeInner) Color.parseColor("#FF0284C7") else Color.parseColor("#FF1E293B")
        canvas.drawRoundRect(rectF, dp(6f), dp(6f), fillPaint)
        canvas.drawRoundRect(rectF, dp(6f), dp(6f), strokePaint)
        canvas.drawText(state.rightSignText.ifBlank { "外側平面" }.take(10), rectF.centerX(), rectF.centerY() + dp(4f), textPaint)

        // 5. 亮黃色粗指引箭頭（攀上左側高架或駛入右側平面）
        if (takeInner) {
            drawThickYellowGuidanceArrow(
                canvas = canvas,
                x0 = w * 0.30f,
                y0 = h * 0.86f,
                x1 = w * 0.34f,
                y1 = h * 0.58f,
                x2 = w * 0.39f,
                y2 = horizonY - dp(2f)
            )
        } else {
            drawThickYellowGuidanceArrow(
                canvas = canvas,
                x0 = w * 0.70f,
                y0 = h * 0.86f,
                x1 = w * 0.66f,
                y1 = h * 0.60f,
                x2 = w * 0.63f,
                y2 = horizonY + dp(12f)
            )
        }

        drawAmapBlueLaneStrip(canvas, w, h)
    }

    // =========================================================================
    // v4.3.0 Google Street View Static API 真實街景路口放大圖 + 高亮轉彎大箭頭疊加
    // =========================================================================
    private fun drawRealStreetViewJunction(canvas: Canvas, w: Float, h: Float, bitmap: android.graphics.Bitmap) {
        // 1. Center-crop 滿版繪製真實 Google 街景照片
        val bw = bitmap.width.toFloat().coerceAtLeast(1f)
        val bh = bitmap.height.toFloat().coerceAtLeast(1f)
        val scale = maxOf(w / bw, h / bh)
        val scaledW = bw * scale
        val scaledH = bh * scale
        val left = (w - scaledW) / 2f
        val top = (h - scaledH) / 2f
        rectF.set(left, top, left + scaledW, top + scaledH)
        canvas.drawBitmap(bitmap, null, rectF, null)

        // 2. 頂部與底部微暗漸層遮罩，確保路名標籤與黃色大箭頭在烈日/夜間街景皆清晰銳利
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.34f,
            Color.parseColor("#AA0D1526"),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h * 0.34f, fillPaint)
        fillPaint.shader = LinearGradient(
            0f, h * 0.62f, 0f, h,
            Color.TRANSPARENT,
            Color.parseColor("#CC0D1526"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, h * 0.62f, w, h, fillPaint)
        fillPaint.shader = null

        // 3. v5.4.1：透視貼地行車路線箭頭（先沿底部進場車道向前推進至路口柏油平面，再順著橫向車道平貼轉出，絕不射向牆面/路牌/天空）
        val relDeg = (((state.exitBearing % 360) + 540) % 360) - 180 // -180..+180
        val isRight = DrivingSanityGuard.isRightManeuver(state.primaryDirection) || relDeg > 18
        val isLeft = DrivingSanityGuard.isLeftManeuver(state.primaryDirection) || relDeg < -18
        val turnSign = when {
            isRight -> 1f
            isLeft -> -1f
            else -> 0f
        }
        val startX = w * (0.50f + turnSign * 0.08f)
        val startY = h * 0.95f
        val pivotX = w * (0.50f + turnSign * 0.04f)
        val pivotY = h * 0.68f
        val endX = (w * (0.50f + turnSign * 0.30f)).coerceIn(dp(30f), w - dp(30f))
        val endY = if (turnSign == 0f) h * 0.57f else h * 0.62f

        path.reset()
        path.moveTo(startX, startY)
        path.lineTo(pivotX, h * 0.74f)
        path.quadTo(pivotX, pivotY, endX, endY)

        // 柔和琥珀外發光 + 深色描邊 + 漸層貼地箭身
        strokePaint.shader = null
        strokePaint.color = Color.parseColor("#44F59E0B")
        strokePaint.strokeWidth = dp(17f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.pathEffect = null
        canvas.drawPath(path, strokePaint)

        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(12.5f)
        canvas.drawPath(path, strokePaint)

        strokePaint.shader = LinearGradient(
            startX, startY, endX, endY,
            Color.parseColor("#FFFDE047"),
            Color.parseColor("#FFF59E0B"),
            Shader.TileMode.CLAMP
        )
        strokePaint.strokeWidth = dp(8.8f)
        canvas.drawPath(path, strokePaint)
        strokePaint.shader = null

        val arrowAngleDeg = Math.toDegrees(atan2((endY - pivotY).toDouble(), (endX - pivotX).toDouble())).toFloat()
        canvas.save()
        canvas.translate(endX, endY)
        canvas.rotate(arrowAngleDeg)
        path.reset()
        path.moveTo(dp(11.5f), 0f)
        path.lineTo(-dp(6f), -dp(9.5f))
        path.lineTo(-dp(6f), dp(9.5f))
        path.close()
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#FFFACC15")
        canvas.drawPath(path, fillPaint)
        strokePaint.color = Color.parseColor("#FF0F172A")
        strokePaint.strokeWidth = dp(1.8f)
        canvas.drawPath(path, strokePaint)
        canvas.restore()

        // 4. 誠實號誌徽章（左上角預留給時速球，不再繪製重複膠囊避免重疊遮擋）
        if (state.trafficLight.isActive) {
            drawStopLineTrafficLightBadge(canvas, w * 0.58f, h * 0.24f, w)
        }
    }

    // =========================================================================
    // v5.4.1 車規深色真實 OpenStreetMap 現地折線路網投影（無醜陋黑格線，100% 貼合實際彎道與岔角）
    // =========================================================================
    private fun drawRealOsmPolylineMiniMap(canvas: Canvas, w: Float, h: Float) {
        // 1. 統一深海軍藍車規底色（移除黑底格線，與 3D 匝道視窗視覺完全一致）
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            Color.parseColor("#FF162235"),
            Color.parseColor("#FF223047"),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        // 車頭向上投影＋依路口距離自動縮放，確保前方待轉彎路口精準落在畫面中央
        val originX = w * 0.50f
        val originY = h * 0.78f
        val distM = state.distanceMeters.coerceIn(25, 220).toFloat()
        val viewRangeM = (distM * 1.55f).coerceIn(75f, 240f)
        val pxPerMeter = (h * 0.62f / viewRangeM).coerceIn(dp(0.9f), dp(3.8f))

        val surfaceWays = state.realRoadPolylines.filter { !it.isBridge }
        val bridgeWays = state.realRoadPolylines.filter { it.isBridge }

        fun roadWidthPx(way: tw.navihud.data.model.OsmRoadPolyline): Float {
            val baseM = when {
                way.highwayType.contains("motorway") || way.highwayType.contains("trunk") -> 13.5f
                way.highwayType.contains("primary") -> 11.5f
                way.highwayType.contains("secondary") -> 9.5f
                way.highwayType.endsWith("_link") -> 8.5f
                else -> 7.2f
            }
            return (baseM * pxPerMeter).coerceIn(dp(11f), dp(42f))
        }

        fun buildWayPath(way: tw.navihud.data.model.OsmRoadPolyline): Path {
            val p = Path()
            way.pointsMeters.forEachIndexed { idx, (dxM, dyM) ->
                val sx = originX + dxM * pxPerMeter
                val sy = originY - dyM * pxPerMeter
                if (idx == 0) p.moveTo(sx, sy) else p.lineTo(sx, sy)
            }
            return p
        }

        // 2. 第一層：平面道路立體水泥護緣白邊線
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.pathEffect = null
        for (way in surfaceWays) {
            val p = buildWayPath(way)
            strokePaint.color = Color.parseColor("#FF94A3B8")
            strokePaint.strokeWidth = roadWidthPx(way) + dp(4.0f)
            canvas.drawPath(p, strokePaint)
        }

        // 3. 第二層：平面道路深藍灰柏油路面 (#2A323D)
        for (way in surfaceWays) {
            val p = buildWayPath(way)
            strokePaint.color = Color.parseColor("#FF2A323D")
            strokePaint.strokeWidth = roadWidthPx(way)
            canvas.drawPath(p, strokePaint)
        }

        // 4. 第三層：平面道路中線（雙向黃線 / 單行白虛線）
        for (way in surfaceWays) {
            val p = buildWayPath(way)
            if (way.isOneWay) {
                strokePaint.color = Color.parseColor("#88FFFFFF")
                strokePaint.strokeWidth = dp(1.2f)
                strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(7f), dp(6f)), 0f)
            } else {
                strokePaint.color = Color.parseColor("#AAFACC15")
                strokePaint.strokeWidth = dp(1.4f)
                strokePaint.pathEffect = null
            }
            canvas.drawPath(p, strokePaint)
        }
        strokePaint.pathEffect = null

        // 5. 第四層：高架橋／立體匝道（加上橋下陰影與淺石板橋面，清楚呈現立體交會層次！）
        for (way in bridgeWays) {
            val p = buildWayPath(way)
            val rw = roadWidthPx(way)
            // 橋體投影陰影
            canvas.save()
            canvas.translate(dp(3.5f), dp(4.5f))
            strokePaint.color = Color.parseColor("#88000000")
            strokePaint.strokeWidth = rw + dp(4f)
            canvas.drawPath(p, strokePaint)
            canvas.restore()

            // 高架護欄白邊線
            strokePaint.color = Color.parseColor("#EEFFFFFF")
            strokePaint.strokeWidth = rw + dp(3.6f)
            canvas.drawPath(p, strokePaint)

            // 高架橋面（比平面略亮，一眼區分橋上/橋下）
            strokePaint.color = Color.parseColor("#FF475569")
            strokePaint.strokeWidth = rw
            canvas.drawPath(p, strokePaint)

            // 高架虛線
            strokePaint.color = Color.parseColor("#BBFFFFFF")
            strokePaint.strokeWidth = dp(1.3f)
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(6f)), 0f)
            canvas.drawPath(p, strokePaint)
            strokePaint.pathEffect = null
        }

        // 6. v5.2.0：將轉向箭頭樞紐與指向精準吸附至 OSM 實際待轉彎道路折線
        val idealJunctionY = (originY - distM * pxPerMeter).coerceIn(h * 0.24f, h * 0.56f)
        var pivotX = originX
        var pivotY = idealJunctionY
        var snappedRad = Math.toRadians((state.exitBearing - 90).toDouble())
        val targetDeg = ((state.exitBearing % 360) + 360) % 360
        val isRightManeuver = state.primaryDirection == ManeuverDirection.TURN_RIGHT ||
            state.primaryDirection == ManeuverDirection.SHARP_RIGHT ||
            state.primaryDirection == ManeuverDirection.SLIGHT_RIGHT ||
            state.primaryDirection == ManeuverDirection.EXIT_RIGHT ||
            state.primaryDirection == ManeuverDirection.MERGE_RIGHT
        val isLeftManeuver = state.primaryDirection == ManeuverDirection.TURN_LEFT ||
            state.primaryDirection == ManeuverDirection.SHARP_LEFT ||
            state.primaryDirection == ManeuverDirection.SLIGHT_LEFT ||
            state.primaryDirection == ManeuverDirection.EXIT_LEFT ||
            state.primaryDirection == ManeuverDirection.MERGE_LEFT
        var bestScore = Float.MAX_VALUE
        for (way in state.realRoadPolylines) {
            val pts = way.pointsMeters
            for (i in 0 until pts.size - 1) {
                val (ax, ay) = pts[i]
                val (bx, by) = pts[i + 1]
                // 候選點需位於前方路口附近 (dx 在 +-35m, dy 在 distM +-45m)
                val segMidX = (ax + bx) * 0.5f
                val segMidY = (ay + by) * 0.5f
                if (kotlin.math.abs(segMidX) > 45f || kotlin.math.abs(segMidY - distM) > 55f) continue
                // 檢查 A->B 與 B->A 兩個方向，找出最貼近 exitBearing 的真實出口道路向量
                for (dirSign in intArrayOf(1, -1)) {
                    val vx = if (dirSign == 1) (bx - ax) else (ax - bx)
                    val vy = if (dirSign == 1) (by - ay) else (ay - by)
                    val segLen = kotlin.math.hypot(vx.toDouble(), vy.toDouble()).toFloat()
                    if (segLen < 4f) continue
                    // 轉為車頭向上方位角 (0=正前, 90=右, 270=左)
                    val segBearing = ((Math.toDegrees(kotlin.math.atan2(vx.toDouble(), vy.toDouble())) % 360.0) + 360.0) % 360.0
                    // 嚴格禁止右轉/右出口吸附至左側道路，或左轉/左出口吸附至右側道路
                    if (isRightManeuver && (segBearing < 5.0 || segBearing > 170.0)) continue
                    if (isLeftManeuver && (segBearing < 190.0 || segBearing > 355.0)) continue
                    val diff = kotlin.math.abs(((segBearing - targetDeg + 540.0) % 360.0) - 180.0).toFloat()
                    if (diff <= 50f) {
                        val px0 = if (dirSign == 1) ax else bx
                        val py0 = if (dirSign == 1) ay else by
                        val distToIdeal = kotlin.math.hypot(px0.toDouble(), (py0 - distM).toDouble()).toFloat()
                        val score = diff * 1.4f + distToIdeal
                        if (score < bestScore) {
                            bestScore = score
                            pivotX = (originX + px0 * pxPerMeter).coerceIn(w * 0.25f, w * 0.75f)
                            pivotY = (originY - py0 * pxPerMeter).coerceIn(h * 0.22f, h * 0.58f)
                            snappedRad = kotlin.math.atan2(-vy.toDouble(), vx.toDouble())
                        }
                    }
                }
            }
        }
        val junctionY = pivotY
        val arrowLen = minOf(w, h) * 0.34f
        val endX = (pivotX + arrowLen * kotlin.math.cos(snappedRad).toFloat()).coerceIn(dp(24f), w - dp(24f))
        val endY = (pivotY + arrowLen * kotlin.math.sin(snappedRad).toFloat()).coerceIn(dp(24f), h * 0.72f)
        drawThickYellowGuidanceArrow(
            canvas = canvas,
            x0 = originX,
            y0 = originY,
            x1 = pivotX,
            y1 = pivotY,
            x2 = endX,
            y2 = endY
        )

        // 7. 自車位置藍色導航箭頭游標
        fillPaint.color = Color.parseColor("#FF38BDF8")
        canvas.drawCircle(originX, originY + dp(8f), dp(7f), fillPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp(2f)
        canvas.drawCircle(originX, originY + dp(8f), dp(7f), strokePaint)

        // 8. 誠實紅綠燈停止線徽章與底部車道藍條（左上角預留給時速球，不繪製重疊膠囊）
        if (state.trafficLight.isActive) {
            drawStopLineTrafficLightBadge(canvas, originX + dp(34f), junctionY - dp(20f), w)
        }
        drawAmapBlueLaneStrip(canvas, w, h)
    }

    // =========================================================================
    // 模式 1：高德 AMapModelCross 真實幾何矢量路口放大圖 (依 OSRM/OSM bearings[] 即時繪製)
    // =========================================================================
    private fun drawRealBearingVectorCross(canvas: Canvas, w: Float, h: Float) {
        // 1. 乾淨高對比高德矢量灰底圖 (日間/夜間對比極清晰)
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#FF1E293B")
        canvas.drawRect(0f, 0f, w, h, fillPaint)

        // 2. 街廓輔助格線（微弱城市街塊，增添高德地圖模型圖空間感）
        fillPaint.color = Color.parseColor("#FF263346")
        canvas.drawRoundRect(RectF(dp(8f), dp(8f), w * 0.34f, h * 0.36f), dp(6f), dp(6f), fillPaint)
        canvas.drawRoundRect(RectF(w * 0.66f, dp(8f), w - dp(8f), h * 0.36f), dp(6f), dp(6f), fillPaint)
        canvas.drawRoundRect(RectF(dp(8f), h * 0.62f, w * 0.30f, h - dp(12f)), dp(6f), dp(6f), fillPaint)
        canvas.drawRoundRect(RectF(w * 0.70f, h * 0.62f, w - dp(8f), h - dp(12f)), dp(6f), dp(6f), fillPaint)

        val cx = w * 0.50f
        val cy = h * 0.44f
        val laneCount = state.laneDirections.size.coerceIn(2, 5)
        val approachArmW = (w * 0.34f).coerceIn(dp(64f), dp(126f))
        val otherArmW = (approachArmW * 0.78f).coerceAtLeast(dp(46f))
        val rayLen = maxOf(w, h) * 0.85f

        val bearings = state.branchBearings.ifEmpty { listOf(0, 90, 180, 270) }
        val entries = state.branchEntries

        // 3. 繪製每一條真實分支道路的深灰柏油與白實邊線
        // 相對車頭角度 convention: 0° = 正上方 (-90° canvas), 90° = 右 (0° canvas), 180° = 正下方 (+90° canvas), 270° = 左 (180° canvas)
        for (idx in bearings.indices) {
            val relDeg = bearings[idx]
            val canvasRad = Math.toRadians((relDeg - 90).toDouble())
            val dx = kotlin.math.cos(canvasRad).toFloat()
            val dy = kotlin.math.sin(canvasRad).toFloat()
            val ex = cx + rayLen * dx
            val ey = cy + rayLen * dy
            val isApproach = angularDiffDeg(relDeg, state.enterBearing) <= 22
            val armW = if (isApproach) approachArmW else otherArmW

            // 白色外路緣線
            strokePaint.shader = null
            strokePaint.color = Color.parseColor("#CCFFFFFF")
            strokePaint.strokeWidth = armW + dp(4f)
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.pathEffect = null
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }

        // 深灰路面疊層 (讓交叉中心無白線貫穿)
        for (idx in bearings.indices) {
            val relDeg = bearings[idx]
            val canvasRad = Math.toRadians((relDeg - 90).toDouble())
            val dx = kotlin.math.cos(canvasRad).toFloat()
            val dy = kotlin.math.sin(canvasRad).toFloat()
            val ex = cx + rayLen * dx
            val ey = cy + rayLen * dy
            val isApproach = angularDiffDeg(relDeg, state.enterBearing) <= 22
            val canEnter = entries.getOrElse(idx) { true }
            val armW = if (isApproach) approachArmW else otherArmW

            strokePaint.color = if (canEnter || isApproach) Color.parseColor("#FF334155") else Color.parseColor("#FF293548")
            strokePaint.strokeWidth = armW
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.pathEffect = null
            canvas.drawLine(cx, cy, ex, ey, strokePaint)
        }

        // 交叉口中心柏油圓盤平滑銜接
        fillPaint.color = Color.parseColor("#FF334155")
        canvas.drawCircle(cx, cy, approachArmW * 0.56f, fillPaint)

        // 4. 繪製各出口臂中央雙黃線 / 禁行紅線標記
        for (idx in bearings.indices) {
            val relDeg = bearings[idx]
            val isApproach = angularDiffDeg(relDeg, state.enterBearing) <= 22
            if (isApproach) continue
            val canEnter = entries.getOrElse(idx) { true }
            val canvasRad = Math.toRadians((relDeg - 90).toDouble())
            val dx = kotlin.math.cos(canvasRad).toFloat()
            val dy = kotlin.math.sin(canvasRad).toFloat()
            val px = -dy
            val py = dx
            val startD = approachArmW * 0.62f

            if (canEnter) {
                strokePaint.color = Color.parseColor("#CCFACC15")
                strokePaint.strokeWidth = dp(1.5f)
                strokePaint.pathEffect = null
                val off = dp(2f)
                canvas.drawLine(cx + dx * startD + px * off, cy + dy * startD + py * off, cx + dx * rayLen + px * off, cy + dy * rayLen + py * off, strokePaint)
                canvas.drawLine(cx + dx * startD - px * off, cy + dy * startD - py * off, cx + dx * rayLen - px * off, cy + dy * rayLen - py * off, strokePaint)
            } else {
                // 不可駛入單行道：繪製柔和紅色橫向禁行標示線
                strokePaint.color = Color.parseColor("#CCEF4444")
                strokePaint.strokeWidth = dp(3f)
                val barHalf = otherArmW * 0.30f
                val bx = cx + dx * (startD + dp(8f))
                val by = cy + dy * (startD + dp(8f))
                canvas.drawLine(bx - px * barHalf, by - py * barHalf, bx + px * barHalf, by + py * barHalf, strokePaint)
            }
        }

        // 5. 繪製進場道路（底部 180°）斑馬線、車道虛線與各車道地面白箭頭
        val vLeft = cx - approachArmW / 2f
        val vRight = cx + approachArmW / 2f
        val stopLineY = cy + approachArmW * 0.50f
        drawZebraCrosswalk(canvas, vLeft + dp(4f), stopLineY, vRight - dp(4f), dp(7f), horizontal = true)

        val hasLanes = state.hasExplicitLaneData && state.laneDirections.isNotEmpty()
        val effectiveLanes = if (hasLanes) state.laneDirections.size.coerceIn(2, 5) else 1
        val laneW = approachArmW / effectiveLanes

        if (hasLanes) {
            strokePaint.color = Color.parseColor("#BBFFFFFF")
            strokePaint.strokeWidth = dp(1.4f)
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(7f), dp(6f)), 0f)
            for (i in 1 until effectiveLanes) {
                val lx = vLeft + i * laneW
                canvas.drawLine(lx, stopLineY + dp(12f), lx, h, strokePaint)
            }
            strokePaint.pathEffect = null

            for (i in 0 until effectiveLanes) {
                val lx = vLeft + (i + 0.5f) * laneW
                val lDir = state.laneDirections.getOrElse(i) { ManeuverDirection.STRAIGHT }
                drawMiniPavementArrow(canvas, lx, stopLineY + dp(23f), lDir, dp(9.5f))
            }
        }

        // 6. 依真實 `exitBearing` 繪製高德風格醒目黃色漸層轉向引導箭頭（無車道資料時依合法側出發，絕不違規橫切）
        val startX = if (hasLanes) {
            val recIdx = state.trajectoryStartLaneIndex.coerceIn(0, effectiveLanes - 1)
            vLeft + (recIdx + 0.5f) * laneW
        } else {
            when {
                DrivingSanityGuard.isLeftManeuver(state.primaryDirection) -> cx - approachArmW * 0.22f
                DrivingSanityGuard.isRightManeuver(state.primaryDirection) -> cx + approachArmW * 0.22f
                else -> cx
            }
        }
        val startY = h * 0.80f
        val exitCanvasRad = Math.toRadians((state.exitBearing - 90).toDouble())
        val targetDist = minOf(w, h) * 0.36f
        val endX = (cx + targetDist * kotlin.math.cos(exitCanvasRad).toFloat()).coerceIn(dp(24f), w - dp(24f))
        val endY = (cy + targetDist * kotlin.math.sin(exitCanvasRad).toFloat()).coerceIn(dp(22f), h * 0.72f)

        drawThickYellowGuidanceArrow(
            canvas = canvas,
            x0 = startX,
            y0 = startY,
            x1 = cx,
            y1 = cy,
            x2 = endX,
            y2 = endY
        )

        // 7. 左上角路口名稱與距離浮動標籤（精簡高辨識）
        val headerText = buildString {
            if (state.distanceMeters > 0) append("${state.distanceMeters}m • ")
            append(state.junctionName.ifBlank { "前方複雜路口" }.take(10))
        }
        textPaint.textSize = dp(10.5f)
        textPaint.textAlign = Paint.Align.LEFT
        val hw = textPaint.measureText(headerText) + dp(16f)
        rectF.set(dp(8f), dp(8f), dp(8f) + hw, dp(28f))
        fillPaint.color = Color.parseColor("#DD0D1526")
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), fillPaint)
        textPaint.color = Color.WHITE
        canvas.drawText(headerText, dp(16f), dp(22f), textPaint)

        // 8. 誠實紅綠燈停止線徽章（僅在真實/已校準來源啟用時顯示）
        if (state.trafficLight.isActive) {
            drawStopLineTrafficLightBadge(canvas, vRight, cy - approachArmW * 0.45f, w)
        }

        // 9. 底部內嵌藍色車道引導板（無 turn:lanes 時自動隱藏）
        drawAmapBlueLaneStrip(canvas, w, h)
    }

    // =========================================================================
    // 模式 2：北斗車道級 3D 60° 沉浸透視模式 (支援一鍵「極簡模式」隱藏建築裝飾)
    // =========================================================================
    private fun drawLaneLevel3DMode(canvas: Canvas, w: Float, h: Float) {
        val horizonY = h * 0.30f

        if (state.isMinimal3dMode) {
            // 極簡模式：純深石板夜幕底色，完全隱藏 3D 建築與裝飾，僅留路線與高光車道
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                Color.parseColor("#FF0B1120"),
                Color.parseColor("#FF1E293B"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
        } else {
            // 車規級深海軍藍 3D 透視背景（高對比、夜間不刺眼，移除雜亂草地與灰色方塊）
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                Color.parseColor("#FF0B1220"),
                Color.parseColor("#FF1E293B"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
        }

        // 60° 俯衝透視主幹道柏油梯形
        val topL = w * 0.35f
        val topR = w * 0.65f
        val botL = w * 0.06f
        val botR = w * 0.94f

        path.reset()
        path.moveTo(botL, h)
        path.lineTo(topL, horizonY)
        path.lineTo(topR, horizonY)
        path.lineTo(botR, h)
        path.close()
        fillPaint.color = Color.parseColor("#FF334155")
        canvas.drawPath(path, fillPaint)

        // 若有右轉／左轉出口分支，繪製透視出口匝道分支路面
        val isRightExit = DrivingSanityGuard.isRightManeuver(state.primaryDirection)
        val isLeftExit = DrivingSanityGuard.isLeftManeuver(state.primaryDirection)
        if (isRightExit) {
            path.reset()
            path.moveTo(w * 0.72f, h * 0.62f)
            path.lineTo(w * 0.60f, horizonY + dp(12f))
            path.lineTo(w, horizonY + dp(8f))
            path.lineTo(w, h * 0.56f)
            path.close()
            fillPaint.color = Color.parseColor("#FF334155")
            canvas.drawPath(path, fillPaint)
        } else if (isLeftExit) {
            path.reset()
            path.moveTo(w * 0.28f, h * 0.62f)
            path.lineTo(w * 0.40f, horizonY + dp(12f))
            path.lineTo(0f, horizonY + dp(8f))
            path.lineTo(0f, h * 0.56f)
            path.close()
            fillPaint.color = Color.parseColor("#FF334155")
            canvas.drawPath(path, fillPaint)
        }

        // 誠實顯示原則：僅在具備真實車道標線 (hasExplicitLaneData) 時繪製多車道虛線與翡翠綠車道色帶；
        // 無車道標線資料時絕不硬猜假車道線，僅保留乾淨路廓與合法側起點轉向大箭頭！
        val hasLanes = state.hasExplicitLaneData && state.laneDirections.isNotEmpty()
        val laneCount = if (hasLanes) state.laneDirections.size.coerceIn(2, 5) else 1

        if (hasLanes) {
            val fallbackRec = when {
                isLeftExit -> 0
                isRightExit -> laneCount - 1
                else -> state.trajectoryStartLaneIndex.coerceIn(0, laneCount - 1)
            }
            val recIndices = state.recommendedLaneIndices.ifEmpty { listOf(fallbackRec) }

            for (i in 0 until laneCount) {
                val f0 = i.toFloat() / laneCount
                val f1 = (i + 1).toFloat() / laneCount
                val bX0 = botL + (botR - botL) * f0
                val bX1 = botL + (botR - botL) * f1
                val tX0 = topL + (topR - topL) * f0
                val tX1 = topL + (topR - topL) * f1

                if (recIndices.contains(i)) {
                    path.reset()
                    path.moveTo(bX0 + dp(4f), h)
                    path.lineTo(tX0 + dp(2f), horizonY + dp(6f))
                    path.lineTo(tX1 - dp(2f), horizonY + dp(6f))
                    path.lineTo(bX1 - dp(4f), h)
                    path.close()
                    fillPaint.shader = LinearGradient(
                        0f, h, 0f, horizonY,
                        Color.parseColor("#CC10B981"),
                        Color.parseColor("#CC06B6D4"),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawPath(path, fillPaint)
                    fillPaint.shader = null
                }

                val midX = ((bX0 + bX1) * 0.5f * 0.72f + (tX0 + tX1) * 0.5f * 0.28f)
                val midY = h * 0.74f
                val lDir = state.laneDirections.getOrElse(i) { ManeuverDirection.STRAIGHT }
                drawMiniPavementArrow(canvas, midX, midY, lDir, dp(11f))
            }
        }

        // 道路左右白實邊線
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp(2.2f)
        strokePaint.pathEffect = null
        canvas.drawLine(botL, h, topL, horizonY, strokePaint)
        canvas.drawLine(botR, h, topR, horizonY, strokePaint)

        if (hasLanes) {
            strokePaint.color = Color.parseColor("#CCFFFFFF")
            strokePaint.strokeWidth = dp(1.5f)
            strokePaint.pathEffect = DashPathEffect(floatArrayOf(dp(10f), dp(8f)), 0f)
            for (i in 1 until laneCount) {
                val f = i.toFloat() / laneCount
                canvas.drawLine(botL + (botR - botL) * f, h, topL + (topR - topL) * f, horizonY, strokePaint)
            }
            strokePaint.pathEffect = null
        }

        // 自車導引大箭頭（嚴格從合法側出發：右轉靠右、左轉靠左，絕不從最左道橫切右轉！）
        val sf = if (hasLanes) {
            val startLane = state.trajectoryStartLaneIndex.coerceIn(0, laneCount - 1)
            (startLane + 0.5f) / laneCount
        } else {
            when {
                isLeftExit -> 0.26f
                isRightExit -> 0.74f
                else -> 0.50f
            }
        }
        val startX = botL + (botR - botL) * sf
        val midX = topL + (topR - topL) * sf
        val endX = when {
            isRightExit -> w * 0.88f
            isLeftExit -> w * 0.12f
            else -> midX
        }
        val endY = if (isRightExit || isLeftExit) horizonY + dp(26f) else horizonY + dp(12f)
        drawThickYellowGuidanceArrow(canvas, startX, h * 0.84f, midX, h * 0.52f, endX, endY)

        drawAmapBlueLaneStrip(canvas, w, h)
    }

    private fun draw3dExtrudedBuilding(canvas: Canvas, x: Float, y: Float, bw: Float, bh: Float) {
        fillPaint.color = Color.parseColor("#FF64748B")
        canvas.drawRect(x, y, x + bw, y + bh, fillPaint)
        fillPaint.color = Color.parseColor("#FF475569")
        path.reset()
        path.moveTo(x + bw, y)
        path.lineTo(x + bw + dp(6f), y + dp(5f))
        path.lineTo(x + bw + dp(6f), y + bh + dp(5f))
        path.lineTo(x + bw, y + bh)
        path.close()
        canvas.drawPath(path, fillPaint)
    }

    // =========================================================================
    // 模式 3：全黑高對比 HUD 抬頭顯示模式 (支援前擋風玻璃垂直鏡像 scaleY = -1)
    // =========================================================================
    private fun drawHudOverlayMode(canvas: Canvas, w: Float, h: Float) {
        // 1. 純 OLED 全黑背景
        fillPaint.shader = null
        fillPaint.color = Color.BLACK
        canvas.drawRect(0f, 0f, w, h, fillPaint)

        canvas.save()
        if (state.isHudMirrored) {
            // 對標 CSS transform: scaleY(-1) 前擋風玻璃垂直反射投影
            canvas.scale(1f, -1f, w / 2f, h / 2f)
        }

        val isOverspeed = state.speedLimitKmh > 0 && state.currentSpeedKmh > state.speedLimitKmh
        val accentColor = if (isOverspeed) Color.parseColor("#FFFF1744") else Color.parseColor("#FF00E5FF")

        // 左側超大高對比轉向箭頭
        val arrowSymbol = when (state.primaryDirection) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
        textPaint.color = accentColor
        textPaint.textSize = minOf(w * 0.24f, h * 0.56f).coerceIn(dp(44f), dp(92f))
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(arrowSymbol, w * 0.18f, h * 0.62f, textPaint)

        // 中央超大距離與下個路名
        val distStr = if (state.distanceMeters > 0) "${state.distanceMeters} m" else "直行巡航"
        textPaint.color = Color.WHITE
        textPaint.textSize = (h * 0.24f).coerceIn(dp(24f), dp(46f))
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(distStr, w * 0.34f, h * 0.44f, textPaint)

        textPaint.color = Color.parseColor("#FF94A3B8")
        textPaint.textSize = (h * 0.11f).coerceIn(dp(13f), dp(22f))
        canvas.drawText(state.junctionName.ifBlank { "前方路口" }.take(12), w * 0.34f, h * 0.68f, textPaint)

        // 右側即時時速與速限警示
        textPaint.color = if (isOverspeed) Color.parseColor("#FFFF1744") else Color.parseColor("#FF4ADE80")
        textPaint.textSize = (h * 0.26f).coerceIn(dp(26f), dp(50f))
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${state.currentSpeedKmh}", w - dp(16f), h * 0.48f, textPaint)

        textPaint.color = Color.parseColor("#FFE2E8F0")
        textPaint.textSize = dp(11.5f)
        val limitText = if (isOverspeed) "超速! 限 ${state.speedLimitKmh}" else "km/h • 限 ${state.speedLimitKmh}"
        canvas.drawText(limitText, w - dp(16f), h * 0.68f, textPaint)

        // 鏡像狀態角標
        textPaint.color = Color.parseColor("#FF38BDF8")
        textPaint.textSize = dp(10f)
        textPaint.textAlign = Paint.Align.LEFT
        val hudBadge = if (state.isHudMirrored) "HUD 鏡像投影 (scaleY=-1)" else "HUD 抬頭顯示"
        canvas.drawText(hudBadge, dp(12f), dp(18f), textPaint)

        canvas.restore()
    }

    // =========================================================================
    // 模式 4：AR 實景導航疊加模式 (對標截圖 4：3D 透視綠黃雙箭頭 >>> + 浮動轉向牌 + 車速)
    // =========================================================================
    private fun drawArNavigationOverlay(canvas: Canvas, w: Float, h: Float) {
        if (!state.isArCameraLive) {
            // 無鏡頭背景時繪製半透明暗夜實景透視路面，保證預覽與降級狀態絕不黑屏或閃退
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                Color.parseColor("#FF0F172A"),
                Color.parseColor("#FF1E293B"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null

            // 模擬道路地平線與兩側車道邊線
            val horY = h * 0.44f
            fillPaint.color = Color.parseColor("#FF273244")
            path.reset()
            path.moveTo(0f, h)
            path.lineTo(w * 0.34f, horY)
            path.lineTo(w * 0.66f, horY)
            path.lineTo(w, h)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        // 1. 繪製 3D 地面透視綠黃發光雙導引箭頭 (`>>>` 平躺於道路並朝轉彎方向彎折)
        val bendX = when {
            DrivingSanityGuard.isRightManeuver(state.primaryDirection) -> w * 0.24f
            DrivingSanityGuard.isLeftManeuver(state.primaryDirection) -> -w * 0.24f
            else -> 0f
        }
        val chevronCount = 4
        for (i in 0 until chevronCount) {
            val t = i.toFloat() / (chevronCount - 1).coerceAtLeast(1) // 0=近處大, 1=遠處小
            val cy = h * (0.84f - t * 0.26f)
            val cx = w * 0.50f + bendX * (t * t)
            val halfW = dp(34f) * (1f - t * 0.42f)
            val depth = dp(16f) * (1f - t * 0.45f)

            path.reset()
            path.moveTo(cx - halfW, cy + depth)
            path.lineTo(cx, cy - depth)
            path.lineTo(cx + halfW, cy + depth)

            // 外層發光翡翠綠描邊
            strokePaint.shader = null
            strokePaint.color = Color.parseColor("#DD10B981")
            strokePaint.strokeWidth = dp(9f) * (1f - t * 0.35f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeJoin = Paint.Join.ROUND
            strokePaint.pathEffect = null
            canvas.drawPath(path, strokePaint)

            // 內層亮黃高光箭頭
            strokePaint.color = Color.parseColor("#FFFDE047")
            strokePaint.strokeWidth = dp(4.5f) * (1f - t * 0.35f)
            canvas.drawPath(path, strokePaint)
        }

        // 2. 頂部右側浮動 AR 轉向牌 (如「20 公尺後 ↱ 榮京東街」)
        val dirGlyph = when (state.primaryDirection) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
        val arTopText = "${if (state.distanceMeters > 0) "${state.distanceMeters}公尺後 " else ""}$dirGlyph ${state.junctionName.ifBlank { "前方路口" }.take(8)}"
        textPaint.textSize = dp(13f)
        textPaint.textAlign = Paint.Align.RIGHT
        val pillW = textPaint.measureText(arTopText) + dp(22f)
        rectF.set(w - pillW - dp(10f), dp(10f), w - dp(10f), dp(38f))
        fillPaint.color = Color.parseColor("#BB0D1526")
        canvas.drawRoundRect(rectF, dp(10f), dp(10f), fillPaint)
        textPaint.color = Color.parseColor("#FF4ADE80")
        canvas.drawText(arTopText, w - dp(20f), dp(29f), textPaint)

        // 3. 左下角浮動 AR 時速讀數 (對標截圖 4 的 `86 KM/H`)
        textPaint.color = Color.WHITE
        textPaint.textSize = dp(26f)
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("${state.currentSpeedKmh}", dp(16f), h - dp(22f), textPaint)
        textPaint.color = Color.parseColor("#FFCBD5E1")
        textPaint.textSize = dp(10f)
        canvas.drawText("KM/H", dp(18f), h - dp(10f), textPaint)

        // 左上角 AR 狀態標示
        val arBadge = if (state.isArCameraLive) "AR 實景鏡頭啟用" else "AR 透視導航模式"
        textPaint.textSize = dp(10f)
        val bw = textPaint.measureText(arBadge) + dp(14f)
        rectF.set(dp(10f), dp(10f), dp(10f) + bw, dp(28f))
        fillPaint.color = Color.parseColor("#BB065F46")
        canvas.drawRoundRect(rectF, dp(8f), dp(8f), fillPaint)
        textPaint.color = Color.WHITE
        canvas.drawText(arBadge, dp(17f), dp(22.5f), textPaint)
    }

    /**
     * 底部動態縮短距離進度條（隨剩餘距離接近 0m 漸短並轉為警示黃／紅）
     */
    private fun drawDistanceProgressBar(canvas: Canvas, w: Float, h: Float) {
        if (state.distanceMeters <= 0) return
        val maxD = state.maxTriggerDistanceMeters.coerceAtLeast(300).toFloat()
        val remainRatio = (state.distanceMeters / maxD).coerceIn(0.05f, 1f)
        val barH = dp(4f)
        val top = h - barH

        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#550F172A")
        canvas.drawRect(0f, top, w, h, fillPaint)

        fillPaint.color = when {
            state.distanceMeters <= 80 -> Color.parseColor("#FFFF1744")
            state.distanceMeters <= 180 -> Color.parseColor("#FFFACC15")
            else -> Color.parseColor("#FF38BDF8")
        }
        canvas.drawRect(0f, top, w * remainRatio, h, fillPaint)
    }

    private fun angularDiffDeg(a: Int, b: Int): Int {
        val diff = kotlin.math.abs(a - b) % 360
        return if (diff > 180) 360 - diff else diff
    }

    /**
     * 判斷是否可安全顯示 Google 實景街景：
     * 若缺乏精準轉向角度資料（例如文字寫靠右/下匝道，但 exitBearing 仍為直行或反向），
     * 強制降級回統一的 3D 匝道/路口示意圖，杜絕「文字靠右、街景箭頭指直行」的危險誤導。
     */
    private fun canRenderStreetViewSafely(bitmap: android.graphics.Bitmap?): Boolean {
        if (bitmap == null || bitmap.isRecycled) return false
        val relDeg = (((state.exitBearing % 360) + 540) % 360) - 180
        val isRight = DrivingSanityGuard.isRightManeuver(state.primaryDirection)
        val isLeft = DrivingSanityGuard.isLeftManeuver(state.primaryDirection)
        if (isRight && relDeg <= 15) return false
        if (isLeft && relDeg >= -15) return false
        if (isHighwayOrRampContext() && kotlin.math.abs(relDeg) < 20) return false
        return true
    }

    private fun isHighwayOrRampContext(): Boolean {
        return state.templateType == JunctionTemplateType.HIGHWAY_EXIT_3D ||
            state.templateType == JunctionTemplateType.TW_BRIDGE_SIGNBOARD_3D ||
            state.templateType == JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D ||
            state.primaryDirection == ManeuverDirection.EXIT_RIGHT ||
            state.primaryDirection == ManeuverDirection.EXIT_LEFT ||
            state.primaryDirection == ManeuverDirection.MERGE_RIGHT ||
            state.primaryDirection == ManeuverDirection.MERGE_LEFT ||
            state.primaryDirection == ManeuverDirection.SLIGHT_RIGHT ||
            state.primaryDirection == ManeuverDirection.SLIGHT_LEFT ||
            state.junctionName.contains("出口") ||
            state.junctionName.contains("匝道") ||
            state.junctionName.contains("交流道") ||
            state.junctionName.contains("高架") ||
            state.junctionName.contains("國道")
    }

    /**
     * 單一主車速圓環（對齊 navihud_fixed_mockup 左上角乾淨圓環，絕不重複顯示 km/h）
     */
    private fun drawTopLeftSpeedCircle(canvas: Canvas) {
        val radius = dp(26f)
        val cx = dp(12f) + radius
        val cy = dp(12f) + radius
        val isOverspeed = state.speedLimitKmh > 0 && state.currentSpeedKmh > state.speedLimitKmh

        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#E60F172A")
        canvas.drawCircle(cx, cy, radius, fillPaint)

        strokePaint.shader = null
        strokePaint.pathEffect = null
        strokePaint.color = if (isOverspeed) Color.parseColor("#FFEF4444") else Color.parseColor("#FF475569")
        strokePaint.strokeWidth = dp(2.8f)
        canvas.drawCircle(cx, cy, radius, strokePaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = if (isOverspeed) Color.parseColor("#FFF87171") else Color.WHITE
        textPaint.textSize = dp(19f)
        canvas.drawText(state.currentSpeedKmh.coerceAtLeast(0).toString(), cx, cy + dp(3f), textPaint)

        textPaint.color = Color.parseColor("#FF94A3B8")
        textPaint.textSize = dp(8.5f)
        canvas.drawText("km/h", cx, cy + dp(14.5f), textPaint)
    }

    private fun drawDataSourceBadge(canvas: Canvas, w: Float, isStreetView: Boolean) {
        val label = if (isStreetView) "實景街景" else "3D 匝道指引"
        textPaint.textSize = dp(10.5f)
        val textW = textPaint.measureText(label)
        val badgeW = textW + dp(18f)
        val badgeH = dp(22f)
        val left = w - badgeW - dp(10f)
        val top = dp(10f)

        rectF.set(left, top, left + badgeW, top + badgeH)
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#FF38BDF8")
        canvas.drawRoundRect(rectF, dp(11f), dp(11f), fillPaint)

        textPaint.color = Color.parseColor("#FF0D1526")
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, rectF.centerX(), rectF.centerY() + dp(3.8f), textPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private data class Quad(val cx: Float, val cy: Float, val ex: Float, val ey: Float)
}
