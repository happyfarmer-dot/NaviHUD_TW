package tw.navihud.engine

import tw.navihud.data.model.JunctionTemplateType
import tw.navihud.data.model.ManeuverDirection

/**
 * 行車合理性防呆閘門 (`DrivingSanityGuard`)
 *
 * 確保 Google Maps 當下導航轉向指令為最高權威，杜絕任何不合理或危險的車道與軌跡組合：
 * 1. 右轉 / 靠右 / 右出口：嚴禁從左轉專用道或最內側(第 0 道, >=3 線道)出發橫切多車道右轉。
 * 2. 左轉 / 靠左 / 左出口 / 迴轉：嚴禁從右轉專用道或最外側(末道, >=3 線道)出發橫切多車道左轉。
 * 3. 直行：嚴禁高亮任何左轉專用或右轉專用車道。
 * 4. 軌跡起點鎖定：右轉一律從推薦合法車道中最靠右者出發；左轉一律從最靠左者出發。
 */
object DrivingSanityGuard {

    data class SanitizedLanePlan(
        val laneDirections: List<ManeuverDirection>,
        val recommendedIndices: List<Int>,
        val trajectoryStartLaneIndex: Int,
        val wasCorrected: Boolean
    )

    fun isLeftManeuver(dir: ManeuverDirection): Boolean {
        return dir == ManeuverDirection.TURN_LEFT ||
                dir == ManeuverDirection.SHARP_LEFT ||
                dir == ManeuverDirection.SLIGHT_LEFT ||
                dir == ManeuverDirection.EXIT_LEFT ||
                dir == ManeuverDirection.MERGE_LEFT ||
                dir == ManeuverDirection.U_TURN
    }

    fun isRightManeuver(dir: ManeuverDirection): Boolean {
        return dir == ManeuverDirection.TURN_RIGHT ||
                dir == ManeuverDirection.SHARP_RIGHT ||
                dir == ManeuverDirection.SLIGHT_RIGHT ||
                dir == ManeuverDirection.EXIT_RIGHT ||
                dir == ManeuverDirection.MERGE_RIGHT
    }

    /**
     * 檢驗單一車道方向與位置是否對當前轉向指令「合法合理」
     */
    fun isLaneLegalForManeuver(
        primaryDirection: ManeuverDirection,
        laneIndex: Int,
        laneCount: Int,
        laneDir: ManeuverDirection
    ): Boolean {
        if (laneCount <= 0 || laneIndex !in 0 until laneCount) return false

        return when {
            isRightManeuver(primaryDirection) -> {
                // 嚴禁使用任何左轉/迴轉專用道來右轉
                if (isLeftManeuver(laneDir)) return false
                // 3 線道以上嚴禁從最內側第 0 道橫切右轉
                if (laneCount >= 3 && laneIndex == 0) return false
                // 優先允許右轉/靠右/直行共道
                laneDir == ManeuverDirection.TURN_RIGHT ||
                        laneDir == ManeuverDirection.SHARP_RIGHT ||
                        laneDir == ManeuverDirection.SLIGHT_RIGHT ||
                        laneDir == ManeuverDirection.EXIT_RIGHT ||
                        laneDir == ManeuverDirection.MERGE_RIGHT ||
                        (laneDir == ManeuverDirection.STRAIGHT && laneIndex == laneCount - 1)
            }

            isLeftManeuver(primaryDirection) -> {
                // 嚴禁使用任何右轉專用道來左轉
                if (isRightManeuver(laneDir)) return false
                // 3 線道以上嚴禁從最外側末車道橫切左轉
                if (laneCount >= 3 && laneIndex == laneCount - 1) return false
                laneDir == ManeuverDirection.TURN_LEFT ||
                        laneDir == ManeuverDirection.SHARP_LEFT ||
                        laneDir == ManeuverDirection.SLIGHT_LEFT ||
                        laneDir == ManeuverDirection.EXIT_LEFT ||
                        laneDir == ManeuverDirection.MERGE_LEFT ||
                        laneDir == ManeuverDirection.U_TURN ||
                        (laneDir == ManeuverDirection.STRAIGHT && laneIndex == 0)
            }

            else -> {
                // 直行：嚴禁高亮任何左轉專用或右轉專用道
                laneDir == ManeuverDirection.STRAIGHT
            }
        }
    }

    /**
     * 針對候選車道列表與候選推薦索引執行強制淨化與合法性修正
     */
    fun sanitizeJunctionLanes(
        primaryDirection: ManeuverDirection,
        candidateLaneDirections: List<ManeuverDirection>,
        candidateRecommendedIndices: List<Int>,
        templateType: JunctionTemplateType = JunctionTemplateType.CROSSROAD_TOP_DOWN
    ): SanitizedLanePlan {
        val baseLanes = if (candidateLaneDirections.size >= 2) {
            candidateLaneDirections
        } else {
            JunctionViewEngine.synthesizeDefaultLaneDirections(3, primaryDirection, templateType)
        }
        val count = baseLanes.size

        // 1. 過濾候選推薦索引，僅保留合法車道
        val legalCandidateIndices = candidateRecommendedIndices
            .distinct()
            .filter { idx -> idx in 0 until count && isLaneLegalForManeuver(primaryDirection, idx, count, baseLanes[idx]) }

        if (legalCandidateIndices.isNotEmpty()) {
            val wasCorrected = legalCandidateIndices.size != candidateRecommendedIndices.distinct().size
            val startIdx = pickTrajectoryStartIndex(primaryDirection, legalCandidateIndices, count)
            return SanitizedLanePlan(
                laneDirections = baseLanes,
                recommendedIndices = legalCandidateIndices,
                trajectoryStartLaneIndex = startIdx,
                wasCorrected = wasCorrected
            )
        }

        // 2. 若候選推薦全部不合法（例如右轉卻指派了第 0 道左轉專用道），從現有車道中尋找合法車道
        val legalFromExisting = baseLanes.indices.filter { idx ->
            isLaneLegalForManeuver(primaryDirection, idx, count, baseLanes[idx])
        }
        if (legalFromExisting.isNotEmpty()) {
            val startIdx = pickTrajectoryStartIndex(primaryDirection, legalFromExisting, count)
            return SanitizedLanePlan(
                laneDirections = baseLanes,
                recommendedIndices = legalFromExisting,
                trajectoryStartLaneIndex = startIdx,
                wasCorrected = true
            )
        }

        // 3. 若現有圖資車道本身完全沒有可配合當前轉向的合法車道，重新合成合法標準幾何車道
        val synthesized = JunctionViewEngine.synthesizeDefaultLaneDirections(count, primaryDirection, templateType)
        val fallbackIndices = synthesized.indices.filter { idx ->
            isLaneLegalForManeuver(primaryDirection, idx, count, synthesized[idx])
        }.ifEmpty {
            when {
                isRightManeuver(primaryDirection) -> listOf(count - 1)
                isLeftManeuver(primaryDirection) -> listOf(0)
                else -> listOf((count / 2).coerceIn(0, count - 1))
            }
        }
        val startIdx = pickTrajectoryStartIndex(primaryDirection, fallbackIndices, count)
        return SanitizedLanePlan(
            laneDirections = synthesized,
            recommendedIndices = fallbackIndices,
            trajectoryStartLaneIndex = startIdx,
            wasCorrected = true
        )
    }

    /**
     * 確保黃色行進軌跡箭頭的出發車道合理：
     * - 右轉取最靠右的合法推薦車道
     * - 左轉取最靠左的合法推薦車道
     * - 直行取中間合法推薦車道
     */
    fun pickTrajectoryStartIndex(
        primaryDirection: ManeuverDirection,
        legalRecommendedIndices: List<Int>,
        laneCount: Int
    ): Int {
        if (legalRecommendedIndices.isEmpty()) {
            return when {
                isRightManeuver(primaryDirection) -> (laneCount - 1).coerceAtLeast(0)
                isLeftManeuver(primaryDirection) -> 0
                else -> (laneCount / 2).coerceIn(0, (laneCount - 1).coerceAtLeast(0))
            }
        }
        return when {
            isRightManeuver(primaryDirection) -> legalRecommendedIndices.maxOrNull() ?: (laneCount - 1)
            isLeftManeuver(primaryDirection) -> legalRecommendedIndices.minOrNull() ?: 0
            else -> legalRecommendedIndices[legalRecommendedIndices.size / 2]
        }.coerceIn(0, (laneCount - 1).coerceAtLeast(0))
    }
}
