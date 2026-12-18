import type {
  AmapJunctionState,
  CrossViewMode,
  CrossViewState,
  LaneDirection,
  LaneInfoItem,
  ManeuverIconType,
  OsrmIntersectionRaw,
  OsrmLaneRaw,
} from '../types/amapJunction';

export const VECTOR_CROSS_TRIGGER_METERS = 300;
export const AUTO_ZOOM_TRIGGER_METERS = 200;
export const SECONDARY_MANEUVER_THRESHOLD_METERS = 150;

/**
 * 將 OSRM / OSM 單一車道方向標籤正規化為標準 LaneDirection
 */
export function normalizeLaneDirection(raw: string): LaneDirection {
  const token = raw.trim().toLowerCase().replace(/_/g, ' ');
  switch (token) {
    case 'left':
      return 'left';
    case 'slight left':
      return 'slight_left';
    case 'sharp left':
      return 'sharp_left';
    case 'right':
      return 'right';
    case 'slight right':
      return 'slight_right';
    case 'sharp right':
      return 'sharp_right';
    case 'uturn':
    case 'reverse':
      return 'uturn';
    default:
      return 'straight';
  }
}

/**
 * 解析 OSRM `intersections[].lanes` 陣列 -> Amap 風格 `LaneInfoItem[]`
 */
export function parseOsrmLanes(lanes?: OsrmLaneRaw[]): LaneInfoItem[] {
  if (!lanes || lanes.length === 0) return [];
  return lanes.map((lane) => {
    const dirs =
      lane.indications && lane.indications.length > 0
        ? lane.indications.map(normalizeLaneDirection)
        : (['straight'] as LaneDirection[]);
    return {
      directions: dirs,
      recommended: Boolean(lane.valid),
      isActive: Boolean(lane.valid),
    };
  });
}

/**
 * 解析 OpenStreetMap `turn:lanes` 標籤（例如 `"left|through|through;right"`）
 * 並依據目標轉向動作計算 `recommended` 與 `isActive` 高亮狀態。
 */
export function parseOsmTurnLanes(
  turnLanesTag: string | null | undefined,
  targetManeuver: ManeuverIconType
): LaneInfoItem[] {
  if (!turnLanesTag || !turnLanesTag.trim()) return [];
  const laneTokens = turnLanesTag
    .split('|')
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
  if (laneTokens.length === 0) return [];

  const desiredDir = maneuverToLaneDirection(targetManeuver);
  return laneTokens.map((token) => {
    const dirs = token
      .split(';')
      .map((part) => normalizeLaneDirection(part))
      .filter((v, idx, arr) => arr.indexOf(v) === idx);
    const matches = dirs.some((d) => isLaneDirectionCompatible(d, desiredDir));
    return {
      directions: dirs.length > 0 ? dirs : ['straight'],
      recommended: matches,
      isActive: matches,
    };
  });
}

function maneuverToLaneDirection(maneuver: ManeuverIconType): LaneDirection {
  switch (maneuver) {
    case 'left':
      return 'left';
    case 'slight_left':
    case 'merge_left':
      return 'slight_left';
    case 'sharp_left':
      return 'sharp_left';
    case 'right':
      return 'right';
    case 'slight_right':
    case 'merge_right':
    case 'highway_exit':
      return 'slight_right';
    case 'sharp_right':
      return 'sharp_right';
    case 'uturn':
      return 'uturn';
    default:
      return 'straight';
  }
}

function isLaneDirectionCompatible(laneDir: LaneDirection, target: LaneDirection): boolean {
  if (laneDir === target) return true;
  if (target === 'slight_right' && laneDir === 'right') return true;
  if (target === 'slight_left' && laneDir === 'left') return true;
  if (target === 'sharp_left' && laneDir === 'left') return true;
  if (target === 'sharp_right' && laneDir === 'right') return true;
  return false;
}

/**
 * 將 OSRM intersection 的絕對羅盤角轉換為「車頭向上 (Heading-Up)」相對角度幾何
 */
export function parseOsrmIntersectionGeometry(
  raw: OsrmIntersectionRaw,
  fallbackHeadingDeg = 0
): Pick<CrossViewState, 'bearings' | 'entry' | 'enterBearing' | 'exitBearing'> {
  const heading =
    typeof raw.in === 'number' && raw.in >= 0 && raw.in < raw.bearings.length
      ? (raw.bearings[raw.in] + 180) % 360
      : fallbackHeadingDeg;

  const relativeBearings = raw.bearings.map((b) => (((b - heading) % 360) + 360) % 360);
  const entry = raw.bearings.map((_, idx) => Boolean(raw.entry?.[idx] ?? true));
  const enterBearing =
    typeof raw.in === 'number' && raw.in >= 0 && raw.in < relativeBearings.length
      ? relativeBearings[raw.in]
      : 180;
  const exitBearing =
    typeof raw.out === 'number' && raw.out >= 0 && raw.out < relativeBearings.length
      ? relativeBearings[raw.out]
      : 0;

  return {
    bearings: relativeBearings,
    entry,
    enterBearing,
    exitBearing,
  };
}

/**
 * 判斷是否為複雜路口（岔路數 >= 3、環島、或高速匝道）
 */
export function isComplexIntersection(crossView: Pick<CrossViewState, 'bearings' | 'isRoundabout' | 'isHighwayRamp'>): boolean {
  return crossView.bearings.length >= 3 || crossView.isRoundabout || crossView.isHighwayRamp;
}

/**
 * 核心觸發與過彎自動收合規則：
 * - 距離複雜路口 <= 300m 且 > 0m 時自動彈出 VectorCrossModal
 * - 距離 > 300m 或已通過路口 (<= 0m) 時自動收合
 * - 若使用者手動切換至 'hud' / 'ar' / '3d_lane' 則依模式顯示，'none' 永遠不彈出放大圖
 */
export function evaluateCrossViewVisibility(
  mode: CrossViewMode,
  distanceMeters: number,
  crossView: Pick<CrossViewState, 'bearings' | 'isRoundabout' | 'isHighwayRamp' | 'triggerThresholdMeters'>
): boolean {
  if (mode === 'none') return false;
  if (mode === 'hud' || mode === 'ar') return true;
  if (mode === '3d_lane') return true;

  const threshold = crossView.triggerThresholdMeters > 0 ? crossView.triggerThresholdMeters : VECTOR_CROSS_TRIGGER_METERS;
  if (distanceMeters <= 0 || distanceMeters > threshold) return false;
  return isComplexIntersection(crossView);
}

/**
 * 智能比例尺縮放（AutoZoom）：
 * - 距離轉彎點 <= 200m 且 > 0m 時自動平滑放大比例尺
 * - 通過路口後還原預設比例尺
 * - 視角鎖定 (autoZoomLocked=true) 時保持目前縮放等級不自動變動
 */
export function computeAutoZoomLevel(
  distanceMeters: number,
  autoZoomLocked: boolean,
  defaultZoom = 16.0,
  turnZoom = 18.2,
  currentZoom = 16.0
): { zoom: number; isZoomedIn: boolean } {
  if (autoZoomLocked) {
    return { zoom: currentZoom, isZoomedIn: false };
  }
  if (distanceMeters > 0 && distanceMeters <= AUTO_ZOOM_TRIGGER_METERS) {
    // 越接近轉折點越平滑放大
    const ratio = 1 - distanceMeters / AUTO_ZOOM_TRIGGER_METERS;
    const zoom = Number((defaultZoom + (turnZoom - defaultZoom) * (0.45 + 0.55 * ratio)).toFixed(2));
    return { zoom, isZoomedIn: true };
  }
  return { zoom: defaultZoom, isZoomedIn: false };
}

/**
 * 連續路口次要轉向判斷：距離 < 150m 且存在次要動作才顯示
 */
export function shouldShowSecondaryManeuver(state: AmapJunctionState): boolean {
  return Boolean(
    state.maneuver.secondaryManeuver &&
      state.maneuver.distanceMeters > 0 &&
      state.maneuver.distanceMeters < SECONDARY_MANEUVER_THRESHOLD_METERS
  );
}

/**
 * HUD 抬頭顯示模式：鏡像投影 CSS transform 計算 (`scaleY(-1)` 前擋風玻璃投影)
 */
export function getHudMirrorCssTransform(isMirrored: boolean): string {
  return isMirrored ? 'scaleY(-1)' : 'none';
}

export function toggleHudMirrorState(state: AmapJunctionState): AmapJunctionState {
  return {
    ...state,
    ui: {
      ...state.ui,
      hudMirrored: !state.ui.hudMirrored,
    },
  };
}

/**
 * 3D 引擎降級決策：若地圖引擎不支援 3D pitch，自動降級為「2D 增強放大模式 + 寬幅車道高亮線」
 */
export function resolve3dModeCapability(
  engineSupports3dPitch: boolean,
  minimal3dMode: boolean
): {
  modeLabel: string;
  targetPitchDeg: number;
  show3dBuildings: boolean;
  laneRibbonWidthPx: number;
} {
  if (!engineSupports3dPitch) {
    return {
      modeLabel: '2D 增強放大模式 + 寬幅車道高亮線（此裝置不支援 3D 傾角）',
      targetPitchDeg: 0,
      show3dBuildings: false,
      laneRibbonWidthPx: 14,
    };
  }
  return {
    modeLabel: minimal3dMode ? '3D 車道級・極簡模式（已隱藏 3D 建築）' : '3D 車道級沉浸視角（傾角 60°・車頭向上）',
    targetPitchDeg: 60,
    show3dBuildings: !minimal3dMode,
    laneRibbonWidthPx: 11,
  };
}

/**
 * 嚴格誠實號誌規則：若無即時資料來源或 `isLive !== true`，回傳 null 優雅隱藏，絕不捏造假秒數
 */
export function getDisplayableTrafficSignal(state: AmapJunctionState) {
  const sig = state.trafficSignal;
  if (!sig || !sig.isLive || sig.phase === 'unknown') return null;
  return sig;
}
