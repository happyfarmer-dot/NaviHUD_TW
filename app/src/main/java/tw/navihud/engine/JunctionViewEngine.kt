package tw.navihud.engine

import tw.navihud.data.local.OsmJunctionEntity
import tw.navihud.data.model.BridgeComplexAction
import tw.navihud.data.model.JunctionTemplateType
import tw.navihud.data.model.JunctionViewState
import tw.navihud.data.model.LaneAndJunctionGuidance
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.model.NavigationInstruction

/**
 * 條件式彈出「路口放大視窗 (Junction View)」三源融合決策引擎
 *
 * 觸發規則：
 * 1. 僅在距離下個路口/分流點 `<= 400m`（且 `> 0m`）時彈出；超過 400m 或純直行巡航時完全隱藏，將地圖視野還給駕駛。
 * 2. 融合順序：
 *    - 來源一：本地快取之 OSM 台灣路口 (`turn:lanes` / `destination:lanes`) 或內建台灣重點複雜高架圖資 (`tw_junctions.json`)
 *    - 來源二：Google Maps 頂部原生車道小箭頭列偵測結果 (`GoogleMapsLaneBarDetector`)
 *    - 來源三：Google Maps 導航通知文字與台灣道路語意標準幾何合成（平面十字 / 高架出口 / 上橋分流看板）
 */
object JunctionViewEngine {

    const val TRIGGER_DISTANCE_METERS = 400
    const val TRIGGER_DISTANCE_HIGHWAY_METERS = 1200

    fun resolveTriggerDistanceMeters(
        nav: NavigationInstruction,
        laneGuidance: LaneAndJunctionGuidance,
        gpsSpeedKmh: Int = 0,
        isElevatedRoad: Boolean = false
    ): Int {
        val combined = "${nav.rawTitle} ${nav.rawText}".trim()
        val isHighwayContext = nav.isExitOrHighway ||
                isElevatedRoad ||
                gpsSpeedKmh >= 70 ||
                laneGuidance.bridgeAction == BridgeComplexAction.ENTER_SYSTEM_RAMP ||
                combined.contains("國道") ||
                combined.contains("快速道路") ||
                combined.contains("高架") ||
                combined.contains("台74") ||
                combined.contains("台64") ||
                combined.contains("台65") ||
                combined.contains("台61") ||
                combined.contains("交流道") ||
                combined.contains("匝道")
        return if (isHighwayContext) TRIGGER_DISTANCE_HIGHWAY_METERS else TRIGGER_DISTANCE_METERS
    }

    /**
     * v5.1.0 高德式觸發規則：
     * - 轉彎／靠左靠右／迴轉／出口匝道 -> 彈出
     * - 直行時僅在「立體高架分流、國道分岔、圓環、五岔以上」才彈出；一般十字路口直行保持地圖清爽
     */
    fun shouldTriggerJunctionView(
        dir: ManeuverDirection,
        combinedText: String,
        isExitOrHighway: Boolean,
        bridgeAction: BridgeComplexAction,
        osmTemplateType: String?,
        osrmArmCount: Int
    ): Boolean {
        val isTurn = dir != ManeuverDirection.STRAIGHT && dir != ManeuverDirection.UNKNOWN
        if (isTurn || isExitOrHighway) return true
        if (bridgeAction == BridgeComplexAction.TAKE_BRIDGE_ON_RAMP ||
            bridgeAction == BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD ||
            bridgeAction == BridgeComplexAction.ENTER_SYSTEM_RAMP ||
            bridgeAction == BridgeComplexAction.MULTI_FORK_LEFT ||
            bridgeAction == BridgeComplexAction.MULTI_FORK_RIGHT ||
            bridgeAction == BridgeComplexAction.MULTI_FORK_CENTER
        ) return true
        if (combinedText.contains("圓環") || combinedText.contains("環島") ||
            combinedText.contains("五岔") || combinedText.contains("多岔")
        ) return true
        val complexOsm = osmTemplateType == JunctionTemplateType.ROUNDABOUT_TOP_DOWN.name ||
            osmTemplateType == JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN.name ||
            osmTemplateType == JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D.name
        return complexOsm || osrmArmCount >= 5
    }

    fun buildJunctionViewState(
        isEnabled: Boolean,
        nav: NavigationInstruction,
        laneGuidance: LaneAndJunctionGuidance,
        nearbyOsmJunction: OsmJunctionEntity?,
        detectedMapsLaneBar: GoogleMapsLaneBarDetector.DetectedMapsLaneBar?,
        trafficLight: tw.navihud.data.model.TrafficLightCountdownState = tw.navihud.data.model.TrafficLightCountdownState(),
        gpsSpeedKmh: Int = 0,
        isElevatedRoad: Boolean = false,
        crossViewMode: tw.navihud.data.model.CrossViewMode = tw.navihud.data.model.CrossViewMode.VECTOR_MODEL,
        vehicleBearingDeg: Float = 0f,
        osrmGeometry: OsrmIntersectionClient.OsrmIntersectionGeometry? = null,
        isMinimal3dMode: Boolean = false,
        isHudMirrored: Boolean = false,
        speedLimitKmh: Int = 60,
        realRoadPolylines: List<tw.navihud.data.model.OsmRoadPolyline> = emptyList(),
        streetViewBitmap: android.graphics.Bitmap? = null
    ): JunctionViewState {
        if (!isEnabled || crossViewMode == tw.navihud.data.model.CrossViewMode.NONE) {
            return JunctionViewState(
                isVisible = false,
                crossViewMode = crossViewMode,
                isMinimal3dMode = isMinimal3dMode,
                isHudMirrored = isHudMirrored
            )
        }

        val dist = nav.distanceMeters
        val dir = nav.primaryDirection
        val combined = "${nav.rawTitle} ${nav.rawText}".trim()

        val hasActionableTurnOrRamp = shouldTriggerJunctionView(
            dir = dir,
            combinedText = combined,
            isExitOrHighway = nav.isExitOrHighway,
            bridgeAction = laneGuidance.bridgeAction,
            osmTemplateType = nearbyOsmJunction?.templateType,
            osrmArmCount = osrmGeometry?.compassBearings?.size ?: 0
        )

        val maxTriggerDist = resolveTriggerDistanceMeters(nav, laneGuidance, gpsSpeedKmh, isElevatedRoad)

        // 核心觸發條件：一般路口 <= 400m（或複雜路口 300m 規範內）；國道/快速道路/高架/時速>=70 提前至 <= 1200m；
        // HUD 與 AR 沉浸模式即使巡航也允許顯示，其餘模式超過閾值或已過彎 (<= 0m) 自動收合！
        val isAlwaysActiveMode = crossViewMode == tw.navihud.data.model.CrossViewMode.HUD ||
                crossViewMode == tw.navihud.data.model.CrossViewMode.AR
        if (!isAlwaysActiveMode && (dist <= 0 || dist > maxTriggerDist || !hasActionableTurnOrRamp)) {
            return JunctionViewState(
                isVisible = false,
                crossViewMode = crossViewMode,
                isMinimal3dMode = isMinimal3dMode,
                isHudMirrored = isHudMirrored
            )
        }

        val displayJunctionName = nav.roadDestination
            .takeIf { it.isNotBlank() && !it.contains("等待") }
            ?: osrmGeometry?.nextRoadName?.takeIf { it.isNotBlank() }
            ?: nearbyOsmJunction?.name.orEmpty()

        val secondaryDir = if (dist in 1..150) nav.secondaryDirection else null

        // 0. 優先採用即時 OSRM 真實路口分支幾何 (intersections[].bearings / entry / lanes)
        if (osrmGeometry != null && osrmGeometry.relativeBearings.size >= 2) {
            val hasExplicitLanes = osrmGeometry.lanes.isNotEmpty()
            val rawLaneDirs = if (hasExplicitLanes) {
                osrmGeometry.lanes.map { it.indications.firstOrNull() ?: ManeuverDirection.STRAIGHT }
            } else {
                emptyList()
            }
            val rawRec = if (hasExplicitLanes) {
                osrmGeometry.lanes.indices.filter { osrmGeometry.lanes[it].isRecommended }
            } else {
                emptyList()
            }
            val sanitized = if (hasExplicitLanes) {
                DrivingSanityGuard.sanitizeJunctionLanes(
                    primaryDirection = dir,
                    candidateLaneDirections = rawLaneDirs,
                    candidateRecommendedIndices = rawRec,
                    templateType = JunctionTemplateType.CROSSROAD_TOP_DOWN
                )
            } else {
                null
            }
            val osrmTemplate = selectTemplateType(combined, nav.isExitOrHighway, laneGuidance.bridgeAction, dir)
            val (leftSign, rightSign, bridgeLabel) = buildSignboardLabels(combined, displayJunctionName, laneGuidance.bridgeAction)
            val clockHourOsrm = extractTargetClockHour(combined, dir)
            // 強制以 Google Maps 當下轉向指令 (dir) 匹配真實分支角度，絕不誤用 OSRM 試探直行之 out 角度！
            val alignedExitBearing = resolveExitBearing(osrmGeometry.relativeBearings, dir, clockHourOsrm)
            val legalDefaultStartLane = when {
                DrivingSanityGuard.isLeftManeuver(dir) -> 0
                DrivingSanityGuard.isRightManeuver(dir) -> 2
                else -> 1
            }
            return JunctionViewState(
                isVisible = true,
                crossViewMode = crossViewMode,
                templateType = osrmTemplate,
                junctionName = displayJunctionName,
                distanceMeters = dist,
                maxTriggerDistanceMeters = maxTriggerDist,
                primaryDirection = dir,
                secondaryDirection = secondaryDir,
                laneCount = sanitized?.laneDirections?.size ?: 0,
                laneDirections = sanitized?.laneDirections ?: emptyList(),
                recommendedLaneIndices = sanitized?.recommendedIndices ?: emptyList(),
                trajectoryStartLaneIndex = sanitized?.trajectoryStartLaneIndex ?: legalDefaultStartLane,
                hasExplicitLaneData = hasExplicitLanes,
                leftSignText = leftSign,
                rightSignText = rightSign,
                bridgeLaneLabel = bridgeLabel,
                junctionArmCount = osrmGeometry.relativeBearings.size,
                branchBearings = osrmGeometry.relativeBearings,
                branchEntries = osrmGeometry.entries,
                enterBearing = osrmGeometry.enterBearingRelative,
                exitBearing = alignedExitBearing,
                realRoadPolylines = realRoadPolylines,
                streetViewBitmap = streetViewBitmap,
                isMinimal3dMode = isMinimal3dMode,
                isHudMirrored = isHudMirrored,
                currentSpeedKmh = gpsSpeedKmh,
                speedLimitKmh = speedLimitKmh,
                dataSourceBadge = if (realRoadPolylines.isNotEmpty()) "OSM 現地實景路網" else "OSRM 真實幾何",
                trafficLight = trafficLight
            )
        }

        // 1. 優先採用 OSM 台灣真實拓撲或內建台灣高架分流點位（強制經由 DrivingSanityGuard 驗證！）
        if (nearbyOsmJunction != null) {
            val template = runCatching {
                JunctionTemplateType.valueOf(nearbyOsmJunction.templateType)
            }.getOrDefault(JunctionTemplateType.CROSSROAD_TOP_DOWN)

            val hasOsmLanes = nearbyOsmJunction.turnLanes.isNotEmpty()
            val rawLaneDirs = nearbyOsmJunction.turnLanes.map { parseOsmTurnToken(it, dir) }
                .ifEmpty {
                    if (detectedMapsLaneBar != null) {
                        synthesizeDefaultLaneDirections(detectedMapsLaneBar.laneCount, dir, template)
                    } else {
                        emptyList()
                    }
                }
            val hasExplicitLanes = hasOsmLanes || detectedMapsLaneBar != null

            val explicitRec = nearbyOsmJunction.recommendedLaneIndicesCsv
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 0 until rawLaneDirs.size }

            val candidateRec = if (explicitRec.isNotEmpty()) {
                explicitRec
            } else if (rawLaneDirs.isNotEmpty()) {
                matchRecommendedLaneIndices(rawLaneDirs, dir)
            } else {
                emptyList()
            }

            val sanitized = if (rawLaneDirs.isNotEmpty()) {
                DrivingSanityGuard.sanitizeJunctionLanes(
                    primaryDirection = dir,
                    candidateLaneDirections = rawLaneDirs,
                    candidateRecommendedIndices = candidateRec,
                    templateType = template
                )
            } else {
                null
            }

            val osmCompassBearings = nearbyOsmJunction.branchBearingsCsv
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
            val osmEntries = nearbyOsmJunction.branchEntriesCsv
                .split(",")
                .mapNotNull {
                    when (it.trim()) {
                        "1", "true" -> true
                        "0", "false" -> false
                        else -> null
                    }
                }
            val relBearings = if (osmCompassBearings.size >= 3) {
                osmCompassBearings.map { OsrmIntersectionClient.toHeadingUpRelativeBearing(it, vehicleBearingDeg) }
            } else {
                synthesizeDefaultBranchBearings(template, dir)
            }
            val relEntries = if (osmEntries.size == relBearings.size) {
                osmEntries
            } else {
                relBearings.map { it != 180 }
            }
            val exitBearing = resolveExitBearing(relBearings, dir, 12)

            val sourceLabel = when {
                sanitized?.wasCorrected == true -> "智慧修正合法車道"
                osmCompassBearings.size >= 3 -> "OSM 真實幾何"
                nearbyOsmJunction.id.startsWith("OSM") -> "OSM 即時車道拓撲"
                else -> "台灣實景路口圖資"
            }

            return JunctionViewState(
                isVisible = true,
                crossViewMode = crossViewMode,
                templateType = template,
                junctionName = displayJunctionName,
                distanceMeters = dist,
                maxTriggerDistanceMeters = maxTriggerDist,
                primaryDirection = dir,
                secondaryDirection = secondaryDir,
                laneCount = sanitized?.laneDirections?.size ?: 0,
                laneDirections = sanitized?.laneDirections ?: emptyList(),
                recommendedLaneIndices = sanitized?.recommendedIndices ?: emptyList(),
                trajectoryStartLaneIndex = sanitized?.trajectoryStartLaneIndex ?: 0,
                hasExplicitLaneData = hasExplicitLanes,
                laneDestinations = nearbyOsmJunction.laneDestinations,
                leftSignText = nearbyOsmJunction.leftSignText,
                rightSignText = nearbyOsmJunction.rightSignText,
                bridgeLaneLabel = nearbyOsmJunction.bridgeLaneLabel,
                junctionArmCount = relBearings.size,
                branchBearings = relBearings,
                branchEntries = relEntries,
                enterBearing = 180,
                exitBearing = exitBearing,
                realRoadPolylines = realRoadPolylines,
                streetViewBitmap = streetViewBitmap,
                isMinimal3dMode = isMinimal3dMode,
                isHudMirrored = isHudMirrored,
                currentSpeedKmh = gpsSpeedKmh,
                speedLimitKmh = speedLimitKmh,
                dataSourceBadge = if (realRoadPolylines.isNotEmpty()) "OSM 現地實景路網" else sourceLabel,
                trafficLight = trafficLight
            )
        }

        val roundaboutExit = extractRoundaboutExitNumber(combined)
        val clockHour = extractTargetClockHour(combined, dir)
        val isInnerElevatedChoice = !combined.contains("平面") && !combined.contains("外側") && !combined.contains("慢車道") &&
                laneGuidance.bridgeAction != BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD

        // 2. 依據實地語意、OSM 與動作自動選擇 6 大實景模板之一（圓環 / 五岔 / 內外高架 / 上橋看板 / 國道出口 / 十字路口）
        val templateType = selectTemplateType(combined, nav.isExitOrHighway, laneGuidance.bridgeAction, dir)

        // 3. 若 Google Maps 頂部原生車道條有偵測到真實車道數，優先採用其車道數與推薦位置（仍須通過 DrivingSanityGuard）
        val laneCount = detectedMapsLaneBar?.laneCount ?: 3

        val rawLaneDirs = synthesizeDefaultLaneDirections(laneCount, dir, templateType)
        val rawRecIndices = detectedMapsLaneBar?.recommendedIndices?.takeIf { it.isNotEmpty() }
            ?: matchRecommendedLaneIndices(rawLaneDirs, dir)

        val sanitized = DrivingSanityGuard.sanitizeJunctionLanes(
            primaryDirection = dir,
            candidateLaneDirections = rawLaneDirs,
            candidateRecommendedIndices = rawRecIndices,
            templateType = templateType
        )

        val synthBearings = synthesizeDefaultBranchBearings(templateType, dir)
        val synthEntries = synthBearings.map { it != 180 }
        val exitBearing = resolveExitBearing(synthBearings, dir, clockHour)

        val sourceBadge = when {
            realRoadPolylines.isNotEmpty() -> "OSM 現地實景路網"
            templateType == JunctionTemplateType.ROUNDABOUT_TOP_DOWN -> "圓環多出口實景"
            templateType == JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN -> "五岔複雜路口實景"
            templateType == JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D -> "內外高架雙層實景"
            detectedMapsLaneBar != null -> "Maps 車道列偵測"
            else -> "智慧路口幾何合成"
        }
        val (leftSign, rightSign, bridgeLabel) = buildSignboardLabels(combined, nav.roadDestination, laneGuidance.bridgeAction)

        return JunctionViewState(
            isVisible = true,
            crossViewMode = crossViewMode,
            templateType = templateType,
            junctionName = displayJunctionName,
            distanceMeters = dist,
            maxTriggerDistanceMeters = maxTriggerDist,
            primaryDirection = dir,
            secondaryDirection = secondaryDir,
            laneCount = sanitized.laneDirections.size,
            laneDirections = sanitized.laneDirections,
            recommendedLaneIndices = sanitized.recommendedIndices,
            trajectoryStartLaneIndex = sanitized.trajectoryStartLaneIndex,
            hasExplicitLaneData = true,
            laneDestinations = emptyList(),
            leftSignText = leftSign,
            rightSignText = rightSign,
            bridgeLaneLabel = bridgeLabel,
            roundaboutExitNumber = roundaboutExit,
            junctionArmCount = synthBearings.size,
            targetClockHour = clockHour,
            takeInnerElevated = isInnerElevatedChoice,
            branchBearings = synthBearings,
            branchEntries = synthEntries,
            enterBearing = 180,
            exitBearing = exitBearing,
            realRoadPolylines = realRoadPolylines,
                streetViewBitmap = streetViewBitmap,
            isMinimal3dMode = isMinimal3dMode,
            isHudMirrored = isHudMirrored,
            currentSpeedKmh = gpsSpeedKmh,
            speedLimitKmh = speedLimitKmh,
            dataSourceBadge = sourceBadge,
            trafficLight = trafficLight
        )
    }

    fun synthesizeDefaultBranchBearings(
        templateType: JunctionTemplateType,
        dir: ManeuverDirection
    ): List<Int> {
        return when (templateType) {
            JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN -> listOf(0, 52, 180, 270, 312)
            JunctionTemplateType.ROUNDABOUT_TOP_DOWN -> listOf(0, 90, 180, 270)
            JunctionTemplateType.HIGHWAY_EXIT_3D -> {
                if (DrivingSanityGuard.isLeftManeuver(dir)) listOf(0, 180, 325) else listOf(0, 35, 180)
            }
            else -> when (dir) {
                ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> listOf(0, 180, 320)
                ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> listOf(0, 40, 180)
                else -> listOf(0, 90, 180, 270)
            }
        }
    }

    fun resolveExitBearing(
        relativeBearings: List<Int>,
        dir: ManeuverDirection,
        clockHour: Int
    ): Int {
        val targetIdeal = when (dir) {
            ManeuverDirection.TURN_LEFT -> 270
            ManeuverDirection.SHARP_LEFT -> 235
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.MERGE_LEFT -> 320
            ManeuverDirection.TURN_RIGHT -> 90
            ManeuverDirection.SHARP_RIGHT -> 125
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT, ManeuverDirection.MERGE_RIGHT -> 40
            ManeuverDirection.U_TURN -> 180
            else -> when (clockHour) {
                9 -> 270
                10, 11 -> 315
                1, 2 -> 45
                3 -> 90
                else -> 0
            }
        }
        val candidates = relativeBearings.filter { it != 180 }
        if (candidates.isEmpty()) return targetIdeal
        return candidates.minByOrNull { b ->
            val d = kotlin.math.abs(b - targetIdeal) % 360
            if (d > 180) 360 - d else d
        } ?: targetIdeal
    }

    /**
     * 路口放大視窗車道防抖鎖定器 (`stabilizeJunctionView`)：
     * 解決接近路口時因 Google Maps 原生車道條或 OSM 節點短暫消失，導致圖框內車道數在 3 車道與 4 車道間反覆跳動的問題。
     * - 針對同一個即將轉彎的路口 (`junctionName` + `primaryDirection`)，一旦顯示即鎖定其車道數與車道拓撲。
     * - 僅允許從低信心度來源（幾何合成）升級至高信心度來源（OSM 現地實景路網 / OSRM / OSM / Maps 車道列），絕不因瞬斷而降級回跳。
     */
    fun stabilizeJunctionView(
        previous: JunctionViewState,
        candidate: JunctionViewState
    ): JunctionViewState {
        if (!candidate.isVisible || !previous.isVisible) return candidate

        val sameJunction = previous.junctionName == candidate.junctionName &&
                previous.primaryDirection == candidate.primaryDirection &&
                previous.templateType == candidate.templateType &&
                previous.crossViewMode == candidate.crossViewMode

        if (!sameJunction) return candidate

        val prevPriority = sourcePriorityRank(previous.dataSourceBadge)
        val candPriority = sourcePriorityRank(candidate.dataSourceBadge)

        // 若新來源信心度低於或等於已鎖定來源，保留已鎖定的車道數與車道排列，僅更新即時距離、紅綠燈、模式屬性與最新現地折線路網！
        return if (candPriority <= prevPriority) {
            previous.copy(
                distanceMeters = candidate.distanceMeters,
                trafficLight = candidate.trafficLight,
                realRoadPolylines = candidate.realRoadPolylines.ifEmpty { previous.realRoadPolylines },
                streetViewBitmap = candidate.streetViewBitmap ?: previous.streetViewBitmap,
                isMinimal3dMode = candidate.isMinimal3dMode,
                isHudMirrored = candidate.isHudMirrored,
                currentSpeedKmh = candidate.currentSpeedKmh,
                speedLimitKmh = candidate.speedLimitKmh
            )
        } else {
            candidate
        }
    }

    private fun sourcePriorityRank(badge: String): Int {
        return when {
            badge.contains("現地實景路網") -> 5
            badge.contains("OSRM") || badge.contains("OSM 真實幾何") -> 4
            badge.contains("OSM") || badge.contains("台灣實景") -> 3
            badge.contains("Maps") || badge.contains("圓環") || badge.contains("五岔") || badge.contains("內外高架") -> 2
            badge.contains("智慧修正") -> 2
            else -> 1
        }
    }

    fun selectTemplateType(
        combinedText: String,
        isExitOrHighway: Boolean,
        bridgeAction: BridgeComplexAction,
        dir: ManeuverDirection
    ): JunctionTemplateType {
        return when {
            // 1. 圓環多出口
            combinedText.contains("圓環") ||
                    combinedText.contains("環島") ||
                    Regex("""第\s*[1-5一二三四五]\s*(?:個)?出口""").containsMatchIn(combinedText) ->
                JunctionTemplateType.ROUNDABOUT_TOP_DOWN

            // 2. 五岔／多岔複雜星狀路口
            combinedText.contains("五岔") ||
                    combinedText.contains("多岔") ||
                    combinedText.contains("五叉") ||
                    combinedText.contains("六岔") ||
                    combinedText.contains("點鐘") ||
                    combinedText.contains("斜左") ||
                    combinedText.contains("斜右") ||
                    dir == ManeuverDirection.SHARP_LEFT ||
                    dir == ManeuverDirection.SHARP_RIGHT ||
                    bridgeAction == BridgeComplexAction.MULTI_FORK_LEFT ||
                    bridgeAction == BridgeComplexAction.MULTI_FORK_RIGHT ->
                JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN

            // 3. 內外高架／快慢分離雙層路線（如內側高架 vs 外側平面、快車道 vs 慢車道）
            (combinedText.contains("內側") || combinedText.contains("外側") ||
                    combinedText.contains("快車道") || combinedText.contains("慢車道") ||
                    combinedText.contains("橋下") || combinedText.contains("側車道")) &&
                    (combinedText.contains("高架") || combinedText.contains("平面") ||
                            combinedText.contains("快速") || combinedText.contains("橋") ||
                            bridgeAction == BridgeComplexAction.TAKE_BRIDGE_ON_RAMP ||
                            bridgeAction == BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD) ->
                JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D

            // 4. 台灣綠底上橋引道看板
            bridgeAction == BridgeComplexAction.TAKE_BRIDGE_ON_RAMP ||
                    bridgeAction == BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD ||
                    combinedText.contains("高架") ||
                    combinedText.contains("上橋") ->
                JunctionTemplateType.TW_BRIDGE_SIGNBOARD_3D

            // 5. 國道／快速道路單側下匝道
            isExitOrHighway ||
                    bridgeAction == BridgeComplexAction.ENTER_SYSTEM_RAMP ||
                    dir == ManeuverDirection.EXIT_LEFT ||
                    dir == ManeuverDirection.EXIT_RIGHT ->
                JunctionTemplateType.HIGHWAY_EXIT_3D

            // 6. 一般平面十字／T 字路口
            else -> JunctionTemplateType.CROSSROAD_TOP_DOWN
        }
    }

    fun extractRoundaboutExitNumber(text: String): Int {
        val m = Regex("""第\s*([1-5一二三四五])\s*(?:個)?出口""").find(text)
        val tok = m?.groupValues?.getOrNull(1) ?: return 2
        return when (tok) {
            "1", "一" -> 1
            "2", "二" -> 2
            "3", "三" -> 3
            "4", "四" -> 4
            "5", "五" -> 5
            else -> 2
        }
    }

    fun extractTargetClockHour(text: String, dir: ManeuverDirection): Int {
        val m = Regex("""(9|10|11|12|1|2|3)\s*點鐘""").find(text)
        m?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return when (dir) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> 9
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> 10
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> 2
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> 3
            else -> 12
        }
    }

    private fun buildSignboardLabels(
        combinedText: String,
        roadDestination: String,
        bridgeAction: BridgeComplexAction
    ): Triple<String, String, String> {
        return when (bridgeAction) {
            BridgeComplexAction.TAKE_BRIDGE_ON_RAMP -> {
                val bridgeName = extractBridgeKeyword(combinedText) ?: roadDestination
                Triple("內側高架：$bridgeName", "外側平面道路", bridgeName)
            }
            BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD -> {
                Triple("內側高架主線", "外側平面：$roadDestination", "外側平面")
            }
            else -> Triple("內側高架/快車道", roadDestination.ifBlank { "外側平面" }, roadDestination)
        }
    }

    private fun extractBridgeKeyword(text: String): String? {
        val regex = Regex("""([^\s，,。、]{2,6}(?:高架道路|高架橋|高架|快速道路))""")
        return regex.find(text)?.groupValues?.getOrNull(1)
    }

    fun parseOsmTurnToken(
        token: String,
        targetDir: ManeuverDirection? = null
    ): ManeuverDirection {
        val parts = token.split(";").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ManeuverDirection.STRAIGHT
        val parsed = parts.map { p ->
            when {
                p.contains("reverse") -> ManeuverDirection.U_TURN
                p.contains("sharp_left") -> ManeuverDirection.SHARP_LEFT
                p.contains("slight_left") -> ManeuverDirection.SLIGHT_LEFT
                p == "left" -> ManeuverDirection.TURN_LEFT
                p.contains("sharp_right") -> ManeuverDirection.SHARP_RIGHT
                p.contains("slight_right") -> ManeuverDirection.SLIGHT_RIGHT
                p == "right" -> ManeuverDirection.TURN_RIGHT
                else -> ManeuverDirection.STRAIGHT
            }
        }
        // 若車道支援多方向（如 through;right）且其中之一吻合目標轉向，優先回傳該方向以保留合法共享車道！
        if (targetDir != null) {
            val matched = parsed.firstOrNull { d ->
                d == targetDir ||
                    (DrivingSanityGuard.isLeftManeuver(targetDir) && DrivingSanityGuard.isLeftManeuver(d)) ||
                    (DrivingSanityGuard.isRightManeuver(targetDir) && DrivingSanityGuard.isRightManeuver(d))
            }
            if (matched != null) return matched
        }
        return parsed.first()
    }

    fun synthesizeDefaultLaneDirections(
        laneCount: Int,
        primaryDir: ManeuverDirection,
        templateType: JunctionTemplateType = JunctionTemplateType.CROSSROAD_TOP_DOWN
    ): List<ManeuverDirection> {
        val count = laneCount.coerceIn(2, 5)
        if (templateType == JunctionTemplateType.HIGHWAY_EXIT_3D) {
            return List(count) { idx ->
                when {
                    idx == count - 1 && (primaryDir == ManeuverDirection.SLIGHT_RIGHT ||
                            primaryDir == ManeuverDirection.EXIT_RIGHT ||
                            primaryDir == ManeuverDirection.TURN_RIGHT) -> ManeuverDirection.SLIGHT_RIGHT
                    idx == 0 && (primaryDir == ManeuverDirection.SLIGHT_LEFT ||
                            primaryDir == ManeuverDirection.EXIT_LEFT ||
                            primaryDir == ManeuverDirection.TURN_LEFT) -> ManeuverDirection.SLIGHT_LEFT
                    else -> ManeuverDirection.STRAIGHT
                }
            }
        }

        if (count == 2) {
            return when {
                DrivingSanityGuard.isLeftManeuver(primaryDir) -> listOf(
                    if (primaryDir == ManeuverDirection.U_TURN) ManeuverDirection.U_TURN else primaryDir,
                    ManeuverDirection.STRAIGHT
                )
                DrivingSanityGuard.isRightManeuver(primaryDir) -> listOf(
                    ManeuverDirection.STRAIGHT,
                    primaryDir
                )
                else -> listOf(ManeuverDirection.STRAIGHT, ManeuverDirection.STRAIGHT)
            }
        }

        return List(count) { idx ->
            when {
                idx == 0 -> when (primaryDir) {
                    ManeuverDirection.U_TURN -> ManeuverDirection.U_TURN
                    ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> ManeuverDirection.SLIGHT_LEFT
                    else -> ManeuverDirection.TURN_LEFT
                }
                idx == count - 1 -> when (primaryDir) {
                    ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> ManeuverDirection.SLIGHT_RIGHT
                    else -> ManeuverDirection.TURN_RIGHT
                }
                else -> ManeuverDirection.STRAIGHT
            }
        }
    }

    fun matchRecommendedLaneIndices(
        laneDirs: List<ManeuverDirection>,
        targetDir: ManeuverDirection
    ): List<Int> {
        val exact = laneDirs.indices.filter { idx ->
            val d = laneDirs[idx]
            when (targetDir) {
                ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT ->
                    d == ManeuverDirection.TURN_LEFT || d == ManeuverDirection.SHARP_LEFT || d == ManeuverDirection.SLIGHT_LEFT
                ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.MERGE_LEFT ->
                    d == ManeuverDirection.SLIGHT_LEFT || d == ManeuverDirection.EXIT_LEFT || d == ManeuverDirection.TURN_LEFT
                ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT ->
                    d == ManeuverDirection.TURN_RIGHT || d == ManeuverDirection.SHARP_RIGHT || d == ManeuverDirection.SLIGHT_RIGHT
                ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT, ManeuverDirection.MERGE_RIGHT ->
                    d == ManeuverDirection.SLIGHT_RIGHT || d == ManeuverDirection.EXIT_RIGHT || d == ManeuverDirection.TURN_RIGHT
                ManeuverDirection.U_TURN -> d == ManeuverDirection.U_TURN || d == ManeuverDirection.TURN_LEFT
                else -> d == ManeuverDirection.STRAIGHT
            }
        }
        if (exact.isNotEmpty()) return exact

        return when (targetDir) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT,
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.U_TURN -> listOf(0)
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT,
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> listOf((laneDirs.size - 1).coerceAtLeast(0))
            else -> listOf((laneDirs.size / 2).coerceIn(0, (laneDirs.size - 1).coerceAtLeast(0)))
        }
    }
}
