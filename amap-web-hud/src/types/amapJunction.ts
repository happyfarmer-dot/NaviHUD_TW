/**
 * 對標「高德地圖 (Amap SDK)」統一多模式路口狀態介面定義
 * 100% 基於開源圖資與免費標準格式 (OSRM / OpenStreetMap / MapLibre GL)
 */

export type ManeuverIconType =
  | 'straight'
  | 'left'
  | 'right'
  | 'slight_left'
  | 'slight_right'
  | 'sharp_left'
  | 'sharp_right'
  | 'uturn'
  | 'roundabout_enter'
  | 'roundabout_exit'
  | 'merge_left'
  | 'merge_right'
  | 'highway_exit';

export type LaneDirection =
  | 'straight'
  | 'left'
  | 'right'
  | 'slight_left'
  | 'slight_right'
  | 'sharp_left'
  | 'sharp_right'
  | 'uturn';

export interface SecondaryManeuver {
  type: ManeuverIconType;
  distanceMeters: number;
  label: string;
}

/** 1. 轉向動作與距離狀態（對標 Amap IconType） */
export interface ManeuverState {
  type: ManeuverIconType;
  distanceMeters: number;
  nextRoadName: string;
  exitRef?: string;
  secondaryManeuver?: SecondaryManeuver | null;
}

/** 2. 單一車道資訊（對標 AMapNaviLaneInfo） */
export interface LaneInfoItem {
  directions: LaneDirection[];
  recommended: boolean;
  isActive: boolean;
}

/** 3. 路口顯示模式與幾何狀態（對標 AMapModelCross + 3D/HUD/AR） */
export type CrossViewMode = 'none' | 'vector_model' | '3d_lane' | 'hud' | 'ar';

export interface CrossViewState {
  mode: CrossViewMode;
  isVisible: boolean;
  /** 車頭向上相對角度 0..359 (0=正前, 90=右, 180=後方來向, 270=左) */
  bearings: number[];
  /** 與 bearings 一一對應，true 表示允許駛入 (對標 OSRM intersections[].entry) */
  entry: boolean[];
  enterBearing: number;
  exitBearing: number;
  isRoundabout: boolean;
  isHighwayRamp: boolean;
  roundaboutExitNumber?: number;
  triggerThresholdMeters: number;
}

/** 4. 路口號誌狀態（無即時資料來源時必須為 null 或 isLive=false，嚴禁顯示假秒數） */
export interface TrafficSignalState {
  isLive: boolean;
  phase: 'red' | 'yellow' | 'green' | 'unknown';
  remainingSeconds?: number;
  sourceLabel?: string;
}

/** 完整導航路口狀態快照 */
export interface AmapJunctionState {
  maneuver: ManeuverState;
  laneInfo: LaneInfoItem[];
  crossView: CrossViewState;
  trafficSignal?: TrafficSignalState | null;
  vehicle: {
    speedKmh: number;
    speedLimitKmh: number;
    headingDeg: number;
    coordinate: [number, number]; // [lng, lat]
  };
  ui: {
    minimal3dMode: boolean;
    hudMirrored: boolean;
    autoZoomLocked: boolean;
    engineSupports3dPitch: boolean;
  };
}

/** OSRM intersections[] 原始節點型別 */
export interface OsrmLaneRaw {
  indications: string[];
  valid: boolean;
}

export interface OsrmIntersectionRaw {
  location: [number, number];
  bearings: number[];
  entry: boolean[];
  in?: number;
  out?: number;
  lanes?: OsrmLaneRaw[];
}
