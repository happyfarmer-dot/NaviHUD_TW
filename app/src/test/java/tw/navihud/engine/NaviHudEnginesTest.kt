package tw.navihud.engine

import org.junit.Assert.*
import org.junit.Test
import tw.navihud.data.importer.CameraDataImporter
import tw.navihud.data.model.DistanceColorTier
import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.model.RoadLevel
import tw.navihud.service.MapsAccessibilityService
import java.io.File

class NaviHudEnginesTest {

    @Test
    fun testIntervalSpeedCalculator_StateMachineAndSafeSpeedFormula() {
        val calc = IntervalSpeedCalculator()
        assertEquals(IntervalZoneState.IDLE, calc.getCurrentStatus().state)

        val entered = calc.enterZone(
            zoneName = "北宜區間測速",
            startCameraId = "TW-INT-101-S",
            endCameraId = "TW-INT-101-E",
            speedLimitKmh = 60,
            totalDistanceMeters = 1800.0
        )
        assertEquals(IntervalZoneState.IN_ZONE, entered.state)

        val speed68Mps = 68.0 / 3.6
        val timeFor600m = 600.0 / speed68Mps
        val midStatus = calc.updateProgress(speed68Mps, timeFor600m)

        assertEquals(IntervalZoneState.IN_ZONE, midStatus.state)
        assertEquals(68.0, midStatus.currentAverageSpeedKmh, 0.5)
        assertEquals(1200.0, midStatus.remainingDistanceMeters, 1.0)
        assertEquals(56.66, midStatus.recommendedSafeSpeedKmh, 0.5)
        assertTrue(midStatus.formattedBannerText.contains("均速 68 km/h"))
        assertTrue(midStatus.formattedBannerText.contains("剩餘 1.2 km"))

        val endStatus = calc.updateProgress(20.0, 70.0)
        assertEquals(IntervalZoneState.EXITED, endStatus.state)
    }

    @Test
    fun testBearingConeAnd15sSpeedProfile3DWeighting() {
        assertTrue(SpatialEnforcementEngine.isWithinBearingCone(45f, 65f))
        assertTrue(SpatialEnforcementEngine.isWithinBearingCone(350f, 5f))
        assertFalse(SpatialEnforcementEngine.isWithinBearingCone(45f, 225f))
        assertFalse(SpatialEnforcementEngine.isWithinBearingCone(45f, 95f))

        // 項目四-2：當進入點位前 15 秒平均速度剖面 (rolling15sAvgSpeedKmh = 76 km/h > 70 km/h)，
        // 即使當前海拔尚未劇烈爬升，也自動判定為高架/快速道路並將下方平面測速點權重降至 0.20f
        val (inferredLevel, surfaceWeight) = SpatialEnforcementEngine.evaluateRoadLevelAndWeight(
            speedKmh = 74.0,
            altitudeMeters = 10.0,
            altitudeDeltaPerSec = 0.0,
            cameraRoadLevel = RoadLevel.SURFACE,
            rolling15sAvgSpeedKmh = 76.0
        )
        assertEquals(RoadLevel.ELEVATED, inferredLevel)
        assertEquals(0.20f, surfaceWeight, 0.01f)
    }

    @Test
    fun testSpeedometerCompensationFormula() {
        assertEquals(106, SpatialEnforcementEngine.calculateDashboardSpeedKmh(100.0, 6))
        assertEquals(84, SpatialEnforcementEngine.calculateDashboardSpeedKmh(75.0, 12))
    }

    @Test
    fun testTunnelDeadReckoningWithLinearAccelerationDecayAnd5sBadge() {
        val dr = TunnelDeadReckoningEngine()
        dr.onRealGpsFixReceived(
            latitude = 24.9185,
            longitude = 121.7340,
            speedMps = 80.0 / 3.6,
            bearing = 140f,
            tunnelNameIfKnown = "雪山隧道",
            initialTunnelRemainingMeters = 3000.0,
            initialCameraDistanceMeters = 500.0
        )

        // 斷訊前 3 秒尚未觸發
        assertFalse(dr.onGpsSignalTickWithoutFix(1.0).isActive)
        assertFalse(dr.onGpsSignalTickWithoutFix(2.0).isActive)

        // 第 4 秒 (> 3.0s) 啟動推算，但尚未達 5 秒徽章門檻
        val status4s = dr.onGpsSignalTickWithoutFix(1.0)
        assertTrue(status4s.isActive)
        assertFalse(status4s.showNoGpsBadge)

        // 模擬隧道內前車煞車，線性加速度計輸入 -1.2 m/s^2 減速
        dr.onLinearAccelerationSample(0f, -1.2f, 0f)
        val status6s = dr.onGpsSignalTickWithoutFix(2.0)
        assertTrue(status6s.isActive)
        assertTrue("斷訊達 6 秒 (>=5s) 應顯示『無 GPS・慣性推算中』徽章", status6s.showNoGpsBadge)
        assertTrue("推算車速應隨線性減速度動態衰減 (< 80 km/h)", status6s.lockedSpeedKmh < 80.0)
    }

    @Test
    fun testBug1Fix_StraightInstructionHidesAmbiguousLanesAndNeverHighlightsTurnOnlyLane() {
        // 截圖案例：「朝興華一路357巷前進」(直行，無明確車道配置) -> 必須直接隱藏車道建議區塊 (isActive = false)
        val straightNoLaneInfo = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = "朝興華一路357巷前進",
            primaryDirection = ManeuverDirection.STRAIGHT,
            secondaryDirection = null,
            distanceMeters = 20
        )
        assertFalse("直行且無明確車道資訊時應隱藏車道建議區塊", straightNoLaneInfo.isActive)

        // 若畫面明確提示「請走中間車道直行」，應顯示車道但嚴禁高亮第 1 左轉專用或第 4 右轉專用車道
        val straightWithExplicitMiddleLane = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = "朝興華一路前進 請走中間車道",
            primaryDirection = ManeuverDirection.STRAIGHT,
            secondaryDirection = null,
            distanceMeters = 150
        )
        assertTrue(straightWithExplicitMiddleLane.isActive)
        val leftTurnLane = straightWithExplicitMiddleLane.lanes.first { it.directionLabel.contains("左轉") }
        val rightTurnLane = straightWithExplicitMiddleLane.lanes.first { it.directionLabel.contains("右轉") }
        assertFalse("直行時嚴禁高亮左轉專用道", leftTurnLane.isRecommended)
        assertFalse("直行時嚴禁高亮右轉專用道", rightTurnLane.isRecommended)
        assertFalse(
            "車道建議文字應精簡且不含 (高亮青色箭頭)",
            straightWithExplicitMiddleLane.recommendedLaneSummary.contains("高亮青色箭頭")
        )
    }

    @Test
    fun testBug3Fix_AccessibilityDynamicNodeTraversalExtractsTaiwanMapsBottomCard() {
        // 模擬截圖中 Google Maps 畫面上的節點（包含路線比較氣泡「慢 3 分鐘」與底部資訊卡「28 分鐘」、「13 公里 • 下午1:59」）
        val simulatedScreenNodes = listOf(
            Pair("前往 興華一路357巷", false),
            Pair("路程時間相近", false),
            Pair("慢 3 分鐘", false),
            Pair("28 分鐘", true),
            Pair("13 公里 • 下午1:59", true)
        )

        val (duration, distance, eta) = MapsAccessibilityService.extractTripSummaryFromNodes(simulatedScreenNodes)
        assertEquals("應排除『慢 3 分鐘』並正確抓取底部『28 分鐘』", "28 分鐘", duration)
        assertEquals("13 公里", distance)
        assertEquals("下午1:59", eta)
    }

    @Test
    fun testGeohashNineGridSpatialIndex() {
        val hash = GeohashUtil.encode(25.0415, 121.5648)
        assertEquals(6, hash.length)
        val neighbors = GeohashUtil.getNineGridNeighbors(25.0415, 121.5648)
        assertEquals("九宮格應包含中心與周圍 8 個網格共 9 個 Geohash", 9, neighbors.size)
        assertTrue(neighbors.contains(hash))
    }

    @Test
    fun testNavigationInstructionParser_ScenarioA_RegexAndChainedManeuver() {
        val parsed = NavigationInstructionParser.parseNotification(
            title = "300公尺後靠右行駛往國道一號，隨後左轉",
            text = "鼎金系統交流道出口"
        )
        assertEquals(300, parsed.distanceMeters)
        assertEquals(DistanceColorTier.AMBER_YELLOW, parsed.colorTier)
        assertEquals(ManeuverDirection.SLIGHT_RIGHT, parsed.primaryDirection)
        assertEquals(ManeuverDirection.TURN_LEFT, parsed.secondaryDirection)
        assertTrue(parsed.highlightedKeywords.any { it.contains("靠右") })
        assertTrue(parsed.highlightedKeywords.any { it.contains("往國道一號") })
        assertTrue(parsed.highlightedKeywords.any { it.contains("交流道") })
    }

    @Test
    fun testBuiltInSpeedCamerasJsonAndCsvImporterWithGeohash() {
        val jsonFile = File("src/main/assets/speed_cameras_tw.json")
        assertTrue("speed_cameras_tw.json should exist", jsonFile.exists())
        val cameras = jsonFile.inputStream().use { CameraDataImporter.parseJsonStream(it) }
        assertTrue("Expected full Taiwan NPA + curated camera database (>= 1900), got ${cameras.size}", cameras.size >= 1900)
        assertTrue(cameras.all { it.geohash.length == 6 })
        assertTrue(cameras.any { it.id.startsWith("NPA-") })
        assertTrue(cameras.any { it.zonePartnerId != null && it.cameraType == tw.navihud.data.model.CameraType.INTERVAL })
        assertTrue(cameras.any { it.inTunnel })

        val csvSample = listOf(
            "id,name,latitude,longitude,speedLimit,bearing,cameraType,roadLevel,violationTags,zonePartnerId,zoneRole,zoneDistanceMeters,inTunnel",
            "CSV-01,測試科技執法路口,25.0415,121.5648,50,90.0,TECH_ENFORCEMENT,SURFACE,未禮讓行人|闖紅燈|跨越雙白線,null,null,null,false"
        )
        val csvParsed = CameraDataImporter.parseCsvLines(csvSample)
        assertEquals(1, csvParsed.size)
        assertEquals(6, csvParsed[0].geohash.length)
        assertEquals(listOf("未禮讓行人", "闖紅燈", "跨越雙白線"), csvParsed[0].violationTags)
    }

    @Test
    fun testLaneBridgeJunctionAndTrafficLightCountdown() {
        val bridgeGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = "160公尺後於複雜五岔路口靠左上建國高架橋",
            primaryDirection = ManeuverDirection.SLIGHT_LEFT,
            secondaryDirection = ManeuverDirection.TURN_RIGHT,
            distanceMeters = 160,
            screenHints = listOf("請走左側第 1、2 車道上建國高架橋", "往 11 點鐘方向左前高架引道")
        )
        assertTrue(bridgeGuidance.isActive)
        assertEquals(tw.navihud.data.model.BridgeComplexAction.TAKE_BRIDGE_ON_RAMP, bridgeGuidance.bridgeAction)
        assertEquals(4, bridgeGuidance.lanes.size)
        assertTrue(bridgeGuidance.lanes[0].isRecommended)
        assertTrue(bridgeGuidance.lanes[1].isRecommended)
        assertFalse(bridgeGuidance.lanes[2].isRecommended)
        assertTrue(bridgeGuidance.junctionClockDirectionText.contains("11 點鐘方向"))

        val surfaceGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = "120公尺後走右側橋下平面側車道，勿上高架橋",
            primaryDirection = ManeuverDirection.SLIGHT_RIGHT,
            secondaryDirection = null,
            distanceMeters = 120
        )
        assertEquals(tw.navihud.data.model.BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD, surfaceGuidance.bridgeAction)
        assertFalse(surfaceGuidance.lanes[0].isRecommended)
        assertTrue(surfaceGuidance.lanes[2].isRecommended)
        assertTrue(surfaceGuidance.lanes[3].isRecommended)

        val tlState = LaneAndComplexJunctionAnalyzer.evaluateTrafficLightCountdown(
            combinedText = "市民大道口 經過 2 個紅綠燈後左轉",
            screenNodes = listOf("經過 2 個紅綠燈"),
            distanceToJunctionMeters = 120,
            currentSpeedKmh = 45,
            previousState = tw.navihud.data.model.TrafficLightCountdownState(isActive = false),
            deltaSeconds = 1
        )
        assertTrue(tlState.isActive)
        assertEquals(2, tlState.upcomingLightCount)
        assertTrue(tlState.remainingSeconds > 0)
        assertTrue(tlState.speedAdviceText.isNotBlank())
    }

    @Test
    fun testAmapStateB_CruisingNoDistance_AndExitGreenBadge() {
        // 1. State B: 直行巡航無距離 -> 隱藏距離欄 (distanceNumberText == ""), 分離「前往」與「崇德路三段」
        val cruise = NavigationInstructionParser.parseNotification(
            title = "前往 崇德路三段",
            text = ""
        )
        assertEquals(0, cruise.distanceMeters)
        assertEquals("", cruise.distanceNumberText)
        assertEquals("前往", cruise.roadPrefix)
        assertEquals("崇德路三段", cruise.roadDestination)
        assertFalse(cruise.isExitOrHighway)

        // 2. State A: 出口/交流道 -> distanceNumberText = "55", distanceUnitText = "m", isExitOrHighway = true
        val exitTurn = NavigationInstructionParser.parseNotification(
            title = "55公尺後靠右行駛往國道一號出口",
            text = "中清交流道"
        )
        assertEquals("55", exitTurn.distanceNumberText)
        assertEquals("m", exitTurn.distanceUnitText)
        assertTrue("包含國道/出口/交流道應觸發翡翠綠方塊", exitTurn.isExitOrHighway)

        // 3. 驗證新版 Google Maps 底部面板「18 分鐘」+「7.8 公里 • 下午9:39」
        val (dur, dist, eta) = MapsAccessibilityService.extractTripSummaryFromNodes(
            listOf(
                Pair("前往 崇德路三段", false),
                Pair("18 分鐘", true),
                Pair("7.8 公里 • 下午9:39", true)
            )
        )
        assertEquals("18 分鐘", dur)
        assertEquals("7.8 公里", dist)
        assertEquals("下午9:39", eta)
    }

    @Test
    fun testJunctionViewEngineAndOsmTopologyFusion() {
        // 1. 載入內建 tw_junctions.json 並驗證新生高架看板資料
        val jctFile = File("src/main/assets/tw_junctions.json")
        assertTrue("tw_junctions.json should exist", jctFile.exists())
        val builtIn = jctFile.inputStream().use { OsmJunctionClient.parseBuiltInJsonStream(it) }
        assertEquals(6, builtIn.size)
        val xinsheng = builtIn.first { it.id == "TW-JCT-XINSHENG-01" }
        assertEquals("TW_BRIDGE_SIGNBOARD_3D", xinsheng.templateType)
        assertEquals(5, xinsheng.laneCount)

        // 2. 距離 > 400m 時應隱藏路口放大視窗
        val farNav = NavigationInstructionParser.parseNotification("800公尺後向左轉進入環中路", "")
        val farJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = farNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertFalse("距離 > 400m 時應隱藏放大視窗", farJv.isVisible)

        // 3. 直行巡航無距離 -> 應隱藏放大視窗
        val straightNav = NavigationInstructionParser.parseNotification("前往 崇德路三段", "")
        val straightJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = straightNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertFalse("純直行巡航應隱藏放大視窗", straightJv.isVisible)

        // 4. <= 400m 靠左走新生高架 -> 彈出 TW_BRIDGE_SIGNBOARD_3D 且第 3 車道(index=2)亮起
        val bridgeNav = NavigationInstructionParser.parseNotification("205公尺後靠左行駛上新生高架道路", "")
        val bridgeJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = bridgeNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = xinsheng,
            detectedMapsLaneBar = null
        )
        assertTrue(bridgeJv.isVisible)
        assertEquals(tw.navihud.data.model.JunctionTemplateType.TW_BRIDGE_SIGNBOARD_3D, bridgeJv.templateType)
        assertEquals(listOf(2), bridgeJv.recommendedLaneIndices)
        assertEquals("新生高架", bridgeJv.bridgeLaneLabel)

        // 5. 驗證 OSM Overpass API JSON 解析 (turn:lanes + destination:lanes)
        val sampleOverpassJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 998877,
                  "center": { "lat": 25.0415, "lon": 121.5648 },
                  "tags": {
                    "highway": "primary",
                    "name": "忠孝東路四段",
                    "turn:lanes": "left|through|through|right",
                    "destination:lanes": "基隆路北|忠孝東路|忠孝東路|基隆路南"
                  }
                }
              ]
            }
        """.trimIndent()
        val parsedOsm = OsmJunctionClient.parseOverpassResponseJson(sampleOverpassJson)
        assertEquals(1, parsedOsm.size)
        assertEquals(4, parsedOsm[0].laneCount)
        assertEquals(listOf("left", "through", "through", "right"), parsedOsm[0].turnLanes)
    }

    @Test
    fun testActiveNavigationScreenDetection() {
        assertFalse(
            MapsAccessibilityService.isActivelyNavigatingScreen(
                nodes = listOf(Pair("當地氛圍", true), Pair("探索", true)),
                foundDuration = "12 分鐘",
                foundDistance = "3.6 公里"
            )
        )
        assertTrue(
            MapsAccessibilityService.isActivelyNavigatingScreen(
                nodes = listOf(Pair("5 分鐘", true), Pair("1.1 公里 • 下午5:22", true)),
                foundDuration = "5 分鐘",
                foundDistance = "1.1 公里"
            )
        )
    }

    @Test
    fun testGovOpenDataCsvParserBidirectionalAndTrafficLightReferenceLabel() {
        val sampleGovCsv = listOf(
            "CityName,RegionName,Address,DeptNm,BranchNm,Longitude,Latitude,direct,limit",
            "臺北市,大安區,基隆路二段與敦化南路二段路口,臺北市政府警察局,交通警察大隊,121.5495,25.0268,雙向,50",
            "新北市,板橋區,文化路二段往台北方向,新北市政府警察局,海山分局,121.4682,25.0241,北,50"
        )
        val parsed = CameraDataImporter.parseGovOpenDataCsvLines(sampleGovCsv)
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].id.startsWith("NPA-"))
        assertTrue("雙向相機應設定 isBidirectional=true", parsed[0].isBidirectional)
        assertEquals(50, parsed[0].speedLimit)
        assertFalse(parsed[1].isBidirectional)
        assertEquals(0f, parsed[1].bearing, 0.01f)

        // 雙向相機在南向 (180°) 行駛時亦應正確匹配
        val southBoundMatch = SpatialEnforcementEngine.findBestCameraAlert(
            lat = 25.0280,
            lon = 121.5495,
            speedKmh = 58.0,
            vehicleBearing = 180f,
            altitudeMeters = 10.0,
            altitudeDeltaPerSec = 0.0,
            candidates = listOf(parsed[0]),
            rolling15sAvgSpeedKmh = 58.0
        )
        assertTrue("雙向測速照相在反方向亦應觸發警示", southBoundMatch != null)

        // 全路線號誌推算需明確標註「推算參考」
        val forcedTl = LaneAndComplexJunctionAnalyzer.evaluateTrafficLightCountdown(
            combinedText = "崇德路三段口 140公尺後左轉",
            screenNodes = emptyList(),
            distanceToJunctionMeters = 140,
            currentSpeedKmh = 38,
            previousState = tw.navihud.data.model.TrafficLightCountdownState(isActive = false),
            deltaSeconds = 1,
            forceEstimateForUpcomingJunction = true
        )
        assertTrue(forcedTl.isActive)
        assertTrue(forcedTl.sourceLabel.contains("推算參考"))
        assertTrue(forcedTl.speedAdviceText.contains("推算參考"))
    }

    @Test
    fun testDrivingSanityGuard_NeverAllowsIllegalCrossLaneTurn() {
        // 1. 重現實測截圖 Bug：Google Maps 指示「270公尺向右轉進入豐樂路13巷」，但鄰近圖資寫死第 0 道左轉專用
        val conflictingCrossroad = tw.navihud.data.local.OsmJunctionEntity(
            id = "TW-JCT-CHONGDE-06",
            name = "崇德路三段口",
            latitude = 24.185,
            longitude = 120.686,
            geohash = "wsqmv0",
            bearing = 0f,
            laneCount = 4,
            turnLanes = listOf("left", "through", "through", "right"),
            laneDestinations = listOf("左轉", "直行", "直行", "右轉"),
            recommendedLaneIndicesCsv = "0", // 故意寫死左轉第 0 道
            templateType = "CROSSROAD_TOP_DOWN",
            leftSignText = "",
            rightSignText = "",
            bridgeLaneLabel = ""
        )
        val rightTurnNav = NavigationInstructionParser.parseNotification(
            title = "270公尺後向右轉進入豐樂路13巷",
            text = "・向右轉進入豐樂路13巷"
        )
        assertEquals(ManeuverDirection.TURN_RIGHT, rightTurnNav.primaryDirection)
        assertFalse("路名不可殘留前導中點", rightTurnNav.roadDestination.startsWith("・"))

        val jv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = rightTurnNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = conflictingCrossroad,
            detectedMapsLaneBar = null
        )
        assertTrue(jv.isVisible)
        assertFalse("右轉嚴禁高亮第 0 道左轉專用道", jv.recommendedLaneIndices.contains(0))
        assertEquals("右轉必須自動修正至最右側第 3 道 (index=3)", listOf(3), jv.recommendedLaneIndices)
        assertEquals("黃色轉彎軌跡起點必須鎖定最右側合法車道", 3, jv.trajectoryStartLaneIndex)

        // 2. 全方向矩陣自我檢驗：窮舉左右轉/直行/迴轉與 2~5 線道，嚴禁任何不合法車道通過
        val allDirs = listOf(
            ManeuverDirection.TURN_LEFT,
            ManeuverDirection.TURN_RIGHT,
            ManeuverDirection.SLIGHT_LEFT,
            ManeuverDirection.SLIGHT_RIGHT,
            ManeuverDirection.STRAIGHT,
            ManeuverDirection.U_TURN
        )
        for (laneCount in 2..5) {
            for (dir in allDirs) {
                val lanes = JunctionViewEngine.synthesizeDefaultLaneDirections(laneCount, dir)
                // 故意傳入全車道作為汙染候選，驗證 Sanity Guard 會完全過濾非法車道
                val sanitized = DrivingSanityGuard.sanitizeJunctionLanes(
                    primaryDirection = dir,
                    candidateLaneDirections = lanes,
                    candidateRecommendedIndices = (0 until laneCount).toList()
                )
                assertTrue("推薦車道不可為空 ($dir, $laneCount)", sanitized.recommendedIndices.isNotEmpty())
                for (recIdx in sanitized.recommendedIndices) {
                    assertTrue(
                        "推薦車道 $recIdx 必須對 $dir 合法 (lanes=${sanitized.laneDirections})",
                        DrivingSanityGuard.isLaneLegalForManeuver(dir, recIdx, sanitized.laneDirections.size, sanitized.laneDirections[recIdx])
                    )
                }
                assertTrue(
                    "軌跡起點 ${sanitized.trajectoryStartLaneIndex} 必須對 $dir 合法",
                    DrivingSanityGuard.isLaneLegalForManeuver(
                        dir,
                        sanitized.trajectoryStartLaneIndex,
                        sanitized.laneDirections.size,
                        sanitized.laneDirections[sanitized.trajectoryStartLaneIndex]
                    )
                )
            }
        }

        // 3. 驗證 100% 不透明度雙軌制：主卡片可達 1.0f，時速膠囊/號誌標記鎖定 <= 0.78f
        val fullOpaqueState = tw.navihud.data.model.HudUiState(overlayOpacityPct = 100)
        assertEquals(1.0f, fullOpaqueState.overlayAlpha, 0.001f)
        assertEquals(0.78f, fullOpaqueState.passthroughSafeAlpha, 0.001f)
    }

    @Test
    fun testTrafficLightCycleAutoLearningAndManualCalibration() {
        val learner = TrafficLightCycleLearner()
        // 平日離峰 (2023-11-15 14:00:00 台北時間)
        val t0 = 1_700_028_000_000L

        // 1. 模擬北向 (0°) 紅燈停等 40 秒後起步 -> 自動學習北向離峰週期
        assertEquals(null, learner.onSpeedSample(0, "OSM-SIG-100", "崇德路三段口", 0f, null, t0))
        val learnedNorth = learner.onSpeedSample(14, "OSM-SIG-100", "崇德路三段口", 0f, null, t0 + 40_000L)
        assertTrue("停等 40 秒後起步應自動學習並回傳週期", learnedNorth != null)
        assertEquals(40, learnedNorth!!.redDurationSec)
        assertEquals("N", learnedNorth.headingQuadrant)
        assertEquals(1, learnedNorth.sampleCount)

        // 驗證分方向隔離：同路口東向 (90°) 與北向 (0°) Key 必須不同
        val keyNorth = learner.buildIntersectionKey("OSM-SIG-100", "崇德路三段口", 0f, t0)
        val keyEast = learner.buildIntersectionKey("OSM-SIG-100", "崇德路三段口", 90f, t0)
        assertFalse("南北向與東西向號誌 Key 不可混用", keyNorth == keyEast)

        // 2. 剛轉綠燈 5 秒後查詢 -> 應為綠燈且 hasReliableCountdown=true
        val greenEval = learner.evaluateFromLearnedCycle(learnedNorth, 100, 40, "OSM-SIG-100", t0 + 45_000L)
        assertEquals(tw.navihud.data.model.TrafficLightPhase.GREEN, greenEval.currentPhase)
        assertTrue(greenEval.hasReliableCountdown)
        assertTrue(greenEval.sourceLabel.contains("已學習"))

        // 3. 誠實分級：僅有 OSM 號誌但尚未學習時，hasReliableCountdown 必為 false（絕不猜假秒）
        val honestOsm = learner.buildHonestOsmAheadOnlyState("崇德路三段口", 95, "OSM-SIG-100")
        assertTrue(honestOsm.isActive)
        assertFalse("未學習路口不可顯示假倒數秒數", honestOsm.hasReliableCountdown)
        assertEquals(0, honestOsm.remainingSeconds)

        // 4. 一鍵手動校準剛轉綠燈 -> 立即鎖定綠燈並標示「手動校準」
        val calibrated = learner.calibrateGreenNow("OSM-SIG-100", "崇德路三段口", 0f, learnedNorth, t0 + 100_000L)
        assertTrue(calibrated.isManuallyCalibrated)
        val calEval = learner.evaluateFromLearnedCycle(calibrated, 80, 35, "OSM-SIG-100", t0 + 102_000L)
        assertEquals(tw.navihud.data.model.TrafficLightPhase.GREEN, calEval.currentPhase)
        assertTrue(calEval.sourceLabel.contains("手動校準"))
    }

    @Test
    fun testCameraVisionAnalyzerOsmSignalsAndRedLightVoiceCountdown() {
        // 1. OSM 真實紅綠燈 JSON 解析 + 正前方 ±45° 錐形匹配（忽略後方與側向）
        val sampleOsmSignals = """
            {
              "elements": [
                { "type": "node", "id": 1001, "lat": 24.1860, "lon": 120.6860, "tags": { "highway": "traffic_signals", "name": "崇德路松竹路口" } },
                { "type": "node", "id": 1002, "lat": 24.1830, "lon": 120.6860, "tags": { "highway": "traffic_signals", "name": "後方路口" } }
              ]
            }
        """.trimIndent()
        val parsedSignals = OsmTrafficSignalClient.parseOverpassSignalsJson(sampleOsmSignals)
        assertEquals(2, parsedSignals.size)
        val aheadMatch = OsmTrafficSignalClient.findNearestAheadSignal(
            vehicleLat = 24.1850,
            vehicleLon = 120.6860,
            vehicleBearing = 0f, // 往正北行駛
            candidates = parsedSignals
        )
        assertTrue("應命中正北前方 111m 的真實紅綠燈", aheadMatch != null)
        assertEquals("OSM-SIG-1001", aheadMatch!!.signal.id)

        // 2. 後鏡頭紅綠燈視覺分析器：在上方 ROI (y=20..36) 繪製黑框紅燈 -> 再切換為綠燈，驗證 3 幀共識與紅轉綠瞬間事件
        val analyzer = TrafficLightVisionAnalyzer()
        val w = 160
        val h = 120
        fun makeFrame(ledColorArgb: Int): IntArray {
            val buf = IntArray(w * h) { 0xFF87CEEB.toInt() } // 淺藍天空背景
            // 黑色號誌燈箱 (x=66..94, y=14..42)
            for (y in 14..42) {
                for (x in 66..94) {
                    buf[y * w + x] = 0xFF141414.toInt()
                }
            }
            // 中央發光 LED 圓盤 (x=74..86, y=22..34)
            for (y in 22..34) {
                for (x in 74..86) {
                    buf[y * w + x] = ledColorArgb
                }
            }
            return buf
        }

        val redFrame = makeFrame(0xFFFF1A1A.toInt())
        val greenFrame = makeFrame(0xFF00E676.toInt())
        val tBase = 1_700_030_000_000L

        analyzer.analyzeArgbFrame(redFrame, w, h, tBase)
        val redConfirmed = analyzer.analyzeArgbFrame(redFrame, w, h, tBase + 1_000L)
        assertEquals(tw.navihud.data.model.TrafficLightPhase.RED, redConfirmed.detectedPhase)
        assertFalse(redConfirmed.justTurnedGreen)

        // 連續兩幀變綠燈 -> 觸發 justTurnedGreen = true
        analyzer.analyzeArgbFrame(greenFrame, w, h, tBase + 15_000L)
        val turnedGreen = analyzer.analyzeArgbFrame(greenFrame, w, h, tBase + 16_000L)
        assertEquals(tw.navihud.data.model.TrafficLightPhase.GREEN, turnedGreen.detectedPhase)
        assertTrue("偵測到紅轉綠應立即觸發 justTurnedGreen 事件", turnedGreen.justTurnedGreen)

        // 3. 紅燈倒數語音文案測試：剩 5 秒提醒準備起步、3-2-1 倒數，未校準或高速行駛中不亂叫
        assertEquals(
            "紅燈剩5秒，準備起步",
            AmapVoiceEngine.buildRedLightCountdownPhrase(
                phase = tw.navihud.data.model.TrafficLightPhase.RED,
                hasReliableCountdown = true,
                remainingSeconds = 5,
                gpsSpeedKmh = 0
            )
        )
        assertEquals("3", AmapVoiceEngine.buildRedLightCountdownPhrase(tw.navihud.data.model.TrafficLightPhase.RED, true, 3, 0))
        assertEquals("2", AmapVoiceEngine.buildRedLightCountdownPhrase(tw.navihud.data.model.TrafficLightPhase.RED, true, 2, 0))
        assertEquals("1", AmapVoiceEngine.buildRedLightCountdownPhrase(tw.navihud.data.model.TrafficLightPhase.RED, true, 1, 0))
        assertEquals(null, AmapVoiceEngine.buildRedLightCountdownPhrase(tw.navihud.data.model.TrafficLightPhase.RED, false, 5, 0))
        assertEquals(null, AmapVoiceEngine.buildRedLightCountdownPhrase(tw.navihud.data.model.TrafficLightPhase.RED, true, 5, 35))
    }

    @Test
    fun testHighwayExitDirectionAndTechEnforcementDatabase() {
        // 1. 「繼續走國道4號」不可誤判為出口右轉，應為 STRAIGHT 且隱藏出口放大視窗
        val mainline = NavigationInstructionParser.parseNotification("90公尺後繼續走國道4號", "")
        assertEquals(ManeuverDirection.STRAIGHT, mainline.primaryDirection)
        assertFalse("繼續走國道不應標記為出口", mainline.isExitOrHighway)
        val mainlineJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = mainline,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertFalse("繼續走國道主線不應彈出右轉下匝道放大圖", mainlineJv.isVisible)

        // 2. 「下匝道，往台74線行駛」與「於 11-台中系統出口」應自動判別為 EXIT_RIGHT 並亮起右側車道
        val exit74 = NavigationInstructionParser.parseNotification("350公尺後下匝道，往台74線行駛", "")
        assertEquals(ManeuverDirection.EXIT_RIGHT, exit74.primaryDirection)
        assertTrue(exit74.isExitOrHighway)
        val exitJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = exit74,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertTrue(exitJv.isVisible)
        assertEquals(3, exitJv.laneCount)
        assertEquals(listOf(2), exitJv.recommendedLaneIndices)
        assertEquals(2, exitJv.trajectoryStartLaneIndex)

        // 3. 高速公路／快速道路 1000m (1.0km) 應提前觸發切換車道視窗 (<= 1200m)，一般平面道路 500m 則維持隱藏 (> 400m)
        val earlyHighwayExit = NavigationInstructionParser.parseNotification("1.0公里後下匝道，往台74線行駛", "")
        val earlyHighwayJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = earlyHighwayExit,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            gpsSpeedKmh = 95,
            isElevatedRoad = true
        )
        assertTrue("高快速道路 1.0km 處應提前彈出切換車道視窗", earlyHighwayJv.isVisible)

        val farSurfaceTurn = NavigationInstructionParser.parseNotification("500公尺後向右轉進入崇德路", "")
        val farSurfaceJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = farSurfaceTurn,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            gpsSpeedKmh = 45,
            isElevatedRoad = false
        )
        assertFalse("一般平面道路 500m 尚不需彈出路口放大視窗", farSurfaceJv.isVisible)

        // 4. 驗證自 SpeedLauncher-v1.4.0 整合之台灣科技執法資料庫 (tech_enforcement_tw.json)
        val techFile = File("src/main/assets/tech_enforcement_tw.json")
        assertTrue("tech_enforcement_tw.json should exist", techFile.exists())
        val techList = techFile.inputStream().use { CameraDataImporter.parseJsonStream(it) }
        assertTrue("Expected >= 1800 Taiwan tech enforcement records, got ${techList.size}", techList.size >= 1800)
        assertTrue(techList.all { it.geohash.length == 6 && it.cameraType == tw.navihud.data.model.CameraType.TECH_ENFORCEMENT })
    }

    @Test
    fun testLaneFlickerLockUnifiedSpeedLimitAndQuietCameraAlerts() {
        // 1. 車道防抖鎖定器：4 車道 (Maps 車道列偵測) 鎖定後，即使瞬間失去原生車道條回落為 3 車道 (幾何合成)，仍應維持 4 車道不閃爍
        val nav = NavigationInstructionParser.parseNotification("220公尺後向右轉進入三民路三段", "")
        val maps4Lanes = GoogleMapsLaneBarDetector.DetectedMapsLaneBar(laneCount = 4, recommendedIndices = listOf(3))
        val locked4 = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = maps4Lanes
        )
        assertEquals(4, locked4.laneCount)

        val transientDropTo3 = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav.copy(distanceMeters = 190),
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertEquals(3, transientDropTo3.laneCount)

        val stabilized = JunctionViewEngine.stabilizeJunctionView(locked4, transientDropTo3)
        assertEquals("同路口瞬間失去 Maps 車道條時必須鎖定原本 4 車道，不可跳回 3 車道", 4, stabilized.laneCount)
        assertEquals(190, stabilized.distanceMeters)

        // 2. 限速牌與語音單一來源同步：區間測速 (60 km/h) 進行中，effectiveSpeedLimitKmh 必為 60，且抑制旁邊 50 km/h 固定測速搶話
        val nearbyCam50 = tw.navihud.data.model.ActiveCameraAlert(
            cameraId = "CAM-50",
            name = "附近固定點",
            distanceMeters = 180.0,
            speedLimitKmh = 50,
            cameraType = tw.navihud.data.model.CameraType.FIXED,
            roadLevel = tw.navihud.data.model.RoadLevel.SURFACE,
            bearingDiffDegrees = 5.0,
            confidenceWeight = 1.0f,
            violationTags = listOf("超速取締"),
            inTunnel = false
        )
        val intervalState = tw.navihud.data.model.HudUiState(
            currentSpeedLimitKmh = 50,
            activeAlert = nearbyCam50,
            intervalZoneStatus = tw.navihud.data.model.IntervalZoneStatus(
                state = tw.navihud.data.model.IntervalZoneState.IN_ZONE,
                speedLimitKmh = 60
            )
        )
        assertEquals(60, intervalState.effectiveSpeedLimitKmh)
        val conflictDecision = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = nearbyCam50,
            effectiveSpeedLimitKmh = intervalState.effectiveSpeedLimitKmh,
            gpsSpeedKmh = 55,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            inIntervalZone = true,
            alreadyAnnounced = false
        )
        assertFalse("區間測速(60)進行中不應播報衝突的固定點(50)", conflictDecision.shouldSpeak)

        // 3. 測速照相僅提醒一次 + 預設僅語音不嗶聲 + 超出設定距離(250m)不吵 + 僅超速模式不吵
        val farDecision = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = nearbyCam50.copy(distanceMeters = 320.0),
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 55,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false
        )
        assertFalse("超過使用者設定 250m 時不應提前吵鬧", farDecision.shouldSpeak)

        val nearVoiceOnly = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = nearbyCam50.copy(distanceMeters = 200.0),
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 48,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false
        )
        assertTrue(nearVoiceOnly.shouldSpeak)
        assertFalse("VOICE_ONLY 模式不應播放刺耳嗶嗶聲", nearVoiceOnly.shouldPlayChime)
        assertTrue(nearVoiceOnly.announcementText.contains("速限50公里"))

        val repeatDecision = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = nearbyCam50.copy(distanceMeters = 150.0),
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 48,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = true
        )
        assertFalse("同一支相機已播報過就不可重複吵鬧", repeatDecision.shouldSpeak)

        val overspeedOnlyUnderLimit = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = nearbyCam50.copy(distanceMeters = 200.0),
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 45,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false
        )
        assertFalse("OVERSPEED_ONLY 模式下未超速應完全安靜", overspeedOnlyUnderLimit.shouldSpeak)

        // 4. 已通過相機（位於車尾正後方）應立即靜音不再觸發
        val passedCam = tw.navihud.data.local.SpeedCameraEntity(
            id = "PASSED-01",
            name = "已通過測速",
            latitude = 24.1840, // 在車南側
            longitude = 120.6860,
            geohash = GeohashUtil.encode(24.1840, 120.6860),
            speedLimit = 50,
            bearing = 0f,
            isBidirectional = true,
            cameraType = tw.navihud.data.model.CameraType.FIXED,
            roadLevel = tw.navihud.data.model.RoadLevel.SURFACE,
            violationTags = listOf("超速取締"),
            zonePartnerId = null,
            zoneRole = null,
            zoneDistanceMeters = null,
            inTunnel = false
        )
        val passedResult = SpatialEnforcementEngine.findBestCameraAlert(
            lat = 24.1850,
            lon = 120.6860,
            speedKmh = 55.0,
            vehicleBearing = 0f, // 車輛往正北開，相機已經在車尾南方 111m 處
            altitudeMeters = 10.0,
            altitudeDeltaPerSec = 0.0,
            candidates = listOf(passedCam),
            alertRadiusMeters = 250.0
        )
        assertEquals("已通過位於車尾後方的測速照相不可再觸發警報", null, passedResult)
    }

    @Test
    fun testAegisAlertFiltersAndComplexJunctionTopologies() {
        // 1. 神盾風格過濾：科技執法開關關閉時靜音；超速寬容值 +5 km/h 內 (速限50開54) 在 OVERSPEED_ONLY 不觸發
        val techCam = tw.navihud.data.model.ActiveCameraAlert(
            cameraId = "TECH-01",
            name = "市區科技執法",
            distanceMeters = 150.0,
            speedLimitKmh = 50,
            cameraType = tw.navihud.data.model.CameraType.TECH_ENFORCEMENT,
            roadLevel = tw.navihud.data.model.RoadLevel.SURFACE,
            bearingDiffDegrees = 0.0,
            confidenceWeight = 1.0f,
            violationTags = listOf("未依標線行駛"),
            inTunnel = false
        )
        val techMuted = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = techCam,
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 45,
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false,
            overspeedToleranceKmh = 5,
            alertTechEnabled = false
        )
        assertFalse("科技執法語音關閉時不應播報", techMuted.shouldSpeak)

        val fixedCam = techCam.copy(cameraId = "FIX-01", cameraType = tw.navihud.data.model.CameraType.FIXED)
        val withinTolerance = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = fixedCam,
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 54, // 54 <= 50 + 5 寬容值內
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false,
            overspeedToleranceKmh = 5
        )
        assertFalse("時速在 速限+寬容值(55) 以內不應觸發超速警報", withinTolerance.shouldSpeak)

        val overTolerance = AmapVoiceEngine.evaluateCameraAlertAudio(
            alert = fixedCam,
            effectiveSpeedLimitKmh = 50,
            gpsSpeedKmh = 58, // 58 > 50 + 5
            alertDistanceM = 250,
            alertMode = tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY,
            inIntervalZone = false,
            alreadyAnnounced = false,
            overspeedToleranceKmh = 5
        )
        assertTrue("超過 速限+寬容值 應觸發超速警報", overTolerance.shouldSpeak)

        // 2. 圓環多出口實景模板：解析「第 3 個出口」並切換為 ROUNDABOUT_TOP_DOWN
        val roundaboutNav = NavigationInstructionParser.parseNotification("180公尺後在圓環的第3個出口下交流道", "仁愛圓環")
        val roundaboutJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = roundaboutNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertTrue(roundaboutJv.isVisible)
        assertEquals(tw.navihud.data.model.JunctionTemplateType.ROUNDABOUT_TOP_DOWN, roundaboutJv.templateType)
        assertEquals(3, roundaboutJv.roundaboutExitNumber)

        // 3. 五岔複雜星狀路口：解析「11點鐘方向」並切換為 FIVE_WAY_STAR_TOP_DOWN
        val fiveWayNav = NavigationInstructionParser.parseNotification("160公尺後於五岔路口往11點鐘方向斜左進入和平東路", "")
        val fiveWayJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = fiveWayNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertTrue(fiveWayJv.isVisible)
        assertEquals(tw.navihud.data.model.JunctionTemplateType.FIVE_WAY_STAR_TOP_DOWN, fiveWayJv.templateType)
        assertEquals(5, fiveWayJv.junctionArmCount)
        assertEquals(11, fiveWayJv.targetClockHour)

        // 4. 內外高架／平面雙層分流實景：解析「外側平面慢車道」並切換為 INNER_OUTER_ELEVATED_SPLIT_3D (takeInnerElevated=false)
        val innerOuterNav = NavigationInstructionParser.parseNotification("260公尺後靠右走外側平面慢車道，勿上內側高架", "")
        val innerOuterJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = innerOuterNav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(
                isActive = true,
                bridgeAction = tw.navihud.data.model.BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD
            ),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null
        )
        assertTrue(innerOuterJv.isVisible)
        assertEquals(tw.navihud.data.model.JunctionTemplateType.INNER_OUTER_ELEVATED_SPLIT_3D, innerOuterJv.templateType)
        assertFalse("靠右走外側平面應設定 takeInnerElevated=false", innerOuterJv.takeInnerElevated)

        // 5. OSM junction=roundabout 解析驗證
        val osmRoundaboutJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 556677,
                  "center": { "lat": 25.0375, "lon": 121.5488 },
                  "tags": { "highway": "primary", "junction": "roundabout", "name": "仁愛圓環" }
                }
              ]
            }
        """.trimIndent()
        val parsedRb = OsmJunctionClient.parseOverpassResponseJson(osmRoundaboutJson)
        assertEquals(1, parsedRb.size)
        assertEquals("ROUNDABOUT_TOP_DOWN", parsedRb[0].templateType)
    }

    @Test
    fun testOsrmIntersectionJsonParsing_BearingsEntryAndLanes() {
        val osrmJson = """
            {
              "routes": [{
                "legs": [{
                  "steps": [{
                    "name": "崇德路三段",
                    "distance": 180.4,
                    "intersections": [{
                      "location": [120.685, 24.191],
                      "bearings": [0, 45, 90, 180, 270],
                      "entry": [true, true, false, false, true],
                      "in": 3,
                      "out": 4,
                      "lanes": [
                        { "indications": ["left"], "valid": true },
                        { "indications": ["straight"], "valid": false },
                        { "indications": ["straight", "right"], "valid": false }
                      ]
                    }]
                  }]
                }]
              }]
            }
        """.trimIndent()

        val parsed = OsrmIntersectionClient.parseOsrmRouteIntersectionsJson(osrmJson)
        assertEquals(1, parsed.size)
        val jct = parsed[0]
        // in=3 (180°) -> 車輛航向 0° (朝北)，因此相對角度保持 [0, 45, 90, 180, 270]
        assertEquals(listOf(0, 45, 90, 180, 270), jct.relativeBearings)
        assertEquals(listOf(true, true, false, false, true), jct.entries)
        assertEquals(180, jct.enterBearingRelative)
        assertEquals(270, jct.exitBearingRelative)
        assertEquals(3, jct.lanes.size)
        assertTrue(jct.lanes[0].isRecommended)
        assertEquals(ManeuverDirection.TURN_LEFT, jct.lanes[0].indications[0])
        assertFalse(jct.lanes[1].isRecommended)
    }

    @Test
    fun testOsmOverpassGeometry_RealMultiArmBranchBearingExtraction() {
        val overpassGeomJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 1001,
                  "center": { "lat": 25.0500, "lon": 121.5500 },
                  "geometry": [
                    { "lat": 25.0490, "lon": 121.5500 },
                    { "lat": 25.0500, "lon": 121.5500 },
                    { "lat": 25.0510, "lon": 121.5500 }
                  ],
                  "tags": { "highway": "primary", "name": "敦化北路", "turn:lanes": "left|through|right" }
                },
                {
                  "type": "way",
                  "id": 1002,
                  "center": { "lat": 25.0500, "lon": 121.5505 },
                  "geometry": [
                    { "lat": 25.0500, "lon": 121.5490 },
                    { "lat": 25.0500, "lon": 121.5500 },
                    { "lat": 25.0500, "lon": 121.5510 }
                  ],
                  "tags": { "highway": "primary", "name": "民生東路" }
                }
              ]
            }
        """.trimIndent()

        val entities = OsmJunctionClient.parseOverpassResponseJson(overpassGeomJson)
        val mainWay = entities.firstOrNull { it.id == "OSM-WAY-1001" }
        assertNotNull("應解析出具備真實幾何分支角度的 OSM 路口", mainWay)
        val bearings = mainWay!!.branchBearingsCsv.split(",").mapNotNull { it.toIntOrNull() }
        assertTrue("共享十字路口節點應至少萃取出 4 個分支方位角，實際=$bearings", bearings.size >= 4)
    }

    @Test
    fun testJunctionPopupThresholdCollapse_NoLaneDegradation_And5ModeHudMirror() {
        val osrmNoLanes = OsrmIntersectionClient.OsrmIntersectionGeometry(
            latitude = 24.150,
            longitude = 120.680,
            compassBearings = listOf(0, 82, 180, 275),
            relativeBearings = listOf(0, 82, 180, 275),
            entries = listOf(true, true, false, true),
            enterBearingRelative = 180,
            exitBearingRelative = 82,
            lanes = emptyList(),
            nextRoadName = "中正路",
            distanceMeters = 220
        )

        // 1. 距離 220m (<= 300m/400m) 應彈出矢量放大圖，且無 lanes 資料時 hasExplicitLaneData 必須為 false（自動隱藏藍條）
        val nav220 = NavigationInstructionParser.parseNotification("220公尺後向右轉進入中正路", "", explicitDistanceMeters = 220)
        val jv220 = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav220,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            osrmGeometry = osrmNoLanes,
            crossViewMode = tw.navihud.data.model.CrossViewMode.VECTOR_MODEL
        )
        assertTrue(jv220.isVisible)
        assertFalse("無 OSRM/OSM lanes 時應設定 hasExplicitLaneData=false 自動隱藏車道藍條", jv220.hasExplicitLaneData)
        assertEquals(82, jv220.exitBearing)

        // 2. 過彎後距離 = 0m 時應自動收合隱藏
        val nav0 = NavigationInstructionParser.parseNotification("向右轉進入中正路", "", explicitDistanceMeters = 0)
        val jv0 = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav0,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            osrmGeometry = osrmNoLanes,
            crossViewMode = tw.navihud.data.model.CrossViewMode.VECTOR_MODEL
        )
        assertFalse("通過路口 (distance=0) 應自動收合路口放大圖", jv0.isVisible)

        // 3. CrossViewMode 僅保留「矢量」與「3D」雙模式切換
        assertEquals(tw.navihud.data.model.CrossViewMode.LANE_3D, tw.navihud.data.model.CrossViewMode.nextMode(tw.navihud.data.model.CrossViewMode.VECTOR_MODEL))
        assertEquals(tw.navihud.data.model.CrossViewMode.VECTOR_MODEL, tw.navihud.data.model.CrossViewMode.nextMode(tw.navihud.data.model.CrossViewMode.LANE_3D))

        val hudMirroredJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav220,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            crossViewMode = tw.navihud.data.model.CrossViewMode.HUD,
            isHudMirrored = true
        )
        assertTrue(hudMirroredJv.isVisible)
        assertTrue("HUD 鏡像模式應正確傳遞 isHudMirrored=true", hudMirroredJv.isHudMirrored)
    }

    @Test
    fun testOsmRealPolylineParsingAndHeadingUpProjection() {
        val overpassJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 9001,
                  "geometry": [
                    { "lat": 25.0500, "lon": 121.5500 },
                    { "lat": 25.0500, "lon": 121.5506 },
                    { "lat": 25.0504, "lon": 121.5510 }
                  ],
                  "tags": { "highway": "motorway_link", "bridge": "yes", "oneway": "yes", "lanes": "2", "name": "建國高架彎道匝道" }
                }
              ]
            }
        """.trimIndent()

        val rawWays = OsmJunctionClient.parseOverpassRoadPolylinesJson(overpassJson)
        assertEquals(1, rawWays.size)
        assertTrue(rawWays[0].isBridge)
        assertTrue(rawWays[0].isOneWay)
        assertEquals(3, rawWays[0].pointsLatLon.size)

        // 車輛朝正東 (heading = 90°) 行駛時，往東 (+lon) 應投影為正前方 (+dyMeters > 0)，往北 (+lat) 應投影為左側 (-dxMeters < 0)
        val projected = OsmJunctionClient.projectPolylinesToHeadingUpMeters(
            rawWays = rawWays,
            originLat = 25.0500,
            originLon = 121.5500,
            vehicleHeadingDeg = 90f
        )
        assertEquals(1, projected.size)
        val pts = projected[0].pointsMeters
        assertEquals(0f, pts[0].first, 0.5f)
        assertEquals(0f, pts[0].second, 0.5f)
        assertTrue("朝東行駛時正東節點應位於車頭前方 (+dy > 40m)", pts[1].second > 40f)
        assertTrue("彎向東北的第三點應向左偏 (-dx < -20m)", pts[2].first < -20f)

        val nav = NavigationInstructionParser.parseNotification("150公尺後靠左行駛上建國高架彎道匝道", "", explicitDistanceMeters = 150)
        val jv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = nav,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            realRoadPolylines = projected
        )
        assertTrue(jv.isVisible)
        assertEquals(1, jv.realRoadPolylines.size)
        assertEquals("OSM 現地實景路網", jv.dataSourceBadge)
    }

    @Test
    fun testV420RealWorldScreenshotRegressions() {
        // 回歸 1（大連路二段截圖）：OSRM 試探直行回傳 out=0° (exitBearingRelative=0)，但 Google Maps 指示「向左轉」
        // -> 必須強制對齊 270° 左轉岔路臂，絕不可畫成直行！
        val osrmStraightProbe = OsrmIntersectionClient.OsrmIntersectionGeometry(
            latitude = 24.172,
            longitude = 120.686,
            compassBearings = listOf(0, 90, 180, 270),
            relativeBearings = listOf(0, 90, 180, 270),
            entries = listOf(true, true, false, true),
            enterBearingRelative = 180,
            exitBearingRelative = 0, // OSRM 試探直行
            lanes = emptyList(),
            nextRoadName = "大連路二段",
            distanceMeters = 100
        )
        val navLeft = NavigationInstructionParser.parseNotification("100公尺後向左轉進入大連路二段", "", explicitDistanceMeters = 100)
        val jvLeft = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = navLeft,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            osrmGeometry = osrmStraightProbe
        )
        assertTrue(jvLeft.isVisible)
        assertEquals("左轉指令必須強制對齊 270° 岔路，不可誤用 OSRM 直行 0°", 270, jvLeft.exitBearing)

        // 回歸 2（臺灣大道截圖）：無車道資料且「向右轉」-> hasExplicitLaneData=false，起點車道絕不可是 0（最左道）！
        val navRight = NavigationInstructionParser.parseNotification("50公尺後向右轉進入臺灣大道", "", explicitDistanceMeters = 50)
        val jvRight = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = navRight,
            laneGuidance = tw.navihud.data.model.LaneAndJunctionGuidance(isActive = true),
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            osrmGeometry = osrmStraightProbe
        )
        assertTrue(jvRight.isVisible)
        assertFalse("無 OSRM lanes 時應設 hasExplicitLaneData=false，不畫假車道線", jvRight.hasExplicitLaneData)
        assertEquals(90, jvRight.exitBearing)
        assertTrue("右轉起點車道不可為 0 (最左道)", jvRight.trajectoryStartLaneIndex > 0)

        // 回歸 3（三民路／市府路截圖）：市區慢速 25 km/h 搭配 GPS 海拔抖動 0.8 m/s -> 必須維持 SURFACE (平面)，絕不誤判橋上！
        val (inferredLevel, _) = SpatialEnforcementEngine.evaluateRoadLevelAndWeight(
            speedKmh = 25.0,
            altitudeMeters = 85.0,
            altitudeDeltaPerSec = 0.8,
            cameraRoadLevel = RoadLevel.SURFACE,
            rolling15sAvgSpeedKmh = 24.0,
            barometerAltitudeDeltaPerSec = 0.05
        )
        assertEquals("市區 25 km/h GPS 海拔微抖動應維持平面道路", RoadLevel.SURFACE, inferredLevel)
    }

    @Test
    fun testGoogleMapsPlatformClient_StreetViewUrlsAndRoadsSpeedLimits() {
        val svUrl = GoogleMapsPlatformClient.buildStreetViewImageUrl(
            latitude = 24.172,
            longitude = 120.686,
            headingDeg = 270.4f,
            apiKey = "TEST_KEY_123"
        )
        assertTrue(svUrl.startsWith("https://maps.googleapis.com/maps/api/streetview?"))
        assertTrue(svUrl.contains("heading=270"))
        assertTrue(svUrl.contains("fov=95"))
        assertTrue(svUrl.contains("pitch=0"))
        assertTrue(svUrl.contains("source=outdoor"))
        assertTrue(svUrl.contains("return_error_code=true"))

        assertEquals("OK", GoogleMapsPlatformClient.parseStreetViewMetadataStatus("""{"status":"OK","pano_id":"abc"}"""))
        assertEquals("ZERO_RESULTS", GoogleMapsPlatformClient.parseStreetViewMetadataStatus("""{"status":"ZERO_RESULTS"}"""))

        val kphJson = """{"speedLimits":[{"placeId":"ChIJ123","speedLimit":50,"units":"KPH"}]}"""
        assertEquals(50, GoogleMapsPlatformClient.parseRoadsSpeedLimitJson(kphJson))

        val mphJson = """{"speedLimits":[{"placeId":"ChIJ456","speedLimit":50,"units":"MPH"}]}"""
        assertEquals(80, GoogleMapsPlatformClient.parseRoadsSpeedLimitJson(mphJson))
    }

    @Test
    fun testV500CodeReviewP0Regressions() {
        // 1. 中文方向解析修正：「南向北」「北向南」「東向西」「西向東」絕不可誤判為雙向！
        assertEquals(Pair(0f, false), CameraDataImporter.parseChineseDirection("南向北"))
        assertEquals(Pair(180f, false), CameraDataImporter.parseChineseDirection("北向南"))
        assertEquals(Pair(270f, false), CameraDataImporter.parseChineseDirection("東向西"))
        assertEquals(Pair(90f, false), CameraDataImporter.parseChineseDirection("西向東"))
        assertEquals(Pair(0f, true), CameraDataImporter.parseChineseDirection("南北雙向"))
        assertEquals(Pair(90f, true), CameraDataImporter.parseChineseDirection("東西雙向"))

        // 2. 下坡路段 (負垂直速度) 絕不可誤判為高架橋上
        val (downhillLevel, _) = SpatialEnforcementEngine.evaluateRoadLevelAndWeight(
            speedKmh = 65.0,
            altitudeMeters = 45.0,
            altitudeDeltaPerSec = -2.2,
            cameraRoadLevel = RoadLevel.SURFACE,
            rolling15sAvgSpeedKmh = 62.0,
            barometerAltitudeDeltaPerSec = -0.9
        )
        assertEquals("下坡應維持 SURFACE 平面道路，不可誤判為高架", RoadLevel.SURFACE, downhillLevel)

        // 3. 夜間平面幹道超速 (>70 km/h) 遇限速 50 平面測速點（無共走廊高架）絕不可被靜音！
        val surfaceCam = tw.navihud.data.local.SpeedCameraEntity(
            id = "TEST-SURF-50",
            name = "測試省道50測速",
            latitude = 24.1810,
            longitude = 120.6850,
            geohash = GeohashUtil.encode(24.1810, 120.6850),
            speedLimit = 50,
            bearing = 0f,
            isBidirectional = false,
            cameraType = tw.navihud.data.model.CameraType.FIXED,
            roadLevel = RoadLevel.SURFACE,
            violationTags = listOf("超速取締")
        )
        val nightAlert = SpatialEnforcementEngine.findBestCameraAlert(
            lat = 24.1800,
            lon = 120.6850,
            speedKmh = 78.0,
            vehicleBearing = 0f,
            altitudeMeters = 10.0,
            altitudeDeltaPerSec = 0.0,
            candidates = listOf(surfaceCam),
            rolling15sAvgSpeedKmh = 76.0
        )
        assertNotNull("無高架共走廊時，平面超速 78 km/h 絕不可抑制 50 測速警報", nightAlert)

        // 4. 複合 OSM turn:lanes ("through;right") 必須保留右轉方向
        assertEquals(
            ManeuverDirection.TURN_RIGHT,
            JunctionViewEngine.parseOsmTurnToken("through;right", ManeuverDirection.TURN_RIGHT)
        )
        assertEquals(
            ManeuverDirection.STRAIGHT,
            JunctionViewEngine.parseOsmTurnToken("through;right", ManeuverDirection.STRAIGHT)
        )

        // 5. 隧道慣性推算：直立車架 Z 軸煞車減速 + 不硬編碼雪山隧道
        val dr = TunnelDeadReckoningEngine()
        dr.onRealGpsFixReceived(24.5, 121.5, 80.0 / 3.6, 0f)
        dr.onLinearAccelerationSample(0f, 0f, -1.8f)
        val st = dr.onGpsSignalTickWithoutFix(4.0)
        assertTrue(st.isActive)
        assertFalse("預設不可硬編碼雪山隧道", st.tunnelName.contains("雪山隧道"))
        assertTrue("Z 軸煞車減速應衰減推算車速 (< 80 km/h)", st.lockedSpeedKmh < 80.0)
    }

    @Test
    fun testV510AmapClarity() {
        assertFalse(JunctionViewEngine.shouldTriggerJunctionView(ManeuverDirection.STRAIGHT, "直行中正路", false, tw.navihud.data.model.BridgeComplexAction.NONE, null, 4))
        assertTrue(JunctionViewEngine.shouldTriggerJunctionView(ManeuverDirection.STRAIGHT, "上高架橋", false, tw.navihud.data.model.BridgeComplexAction.TAKE_BRIDGE_ON_RAMP, null, 3))
        assertTrue(JunctionViewEngine.shouldTriggerJunctionView(ManeuverDirection.STRAIGHT, "進入圓環", false, tw.navihud.data.model.BridgeComplexAction.NONE, null, 3))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.PRE, AmapVoiceEngine.decideTurnVoiceStage(500, false))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.LANE, AmapVoiceEngine.decideTurnVoiceStage(200, false))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.EXEC, AmapVoiceEngine.decideTurnVoiceStage(40, false))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.NONE, AmapVoiceEngine.decideTurnVoiceStage(380, false))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.PRE, AmapVoiceEngine.decideTurnVoiceStage(1200, true))
        assertEquals(AmapVoiceEngine.TurnVoiceStage.EXEC, AmapVoiceEngine.decideTurnVoiceStage(100, true))
    }
}
