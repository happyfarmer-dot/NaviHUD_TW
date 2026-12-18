import type { AmapJunctionState, CrossViewMode } from '../types/amapJunction';
import {
  evaluateCrossViewVisibility,
  parseOsrmIntersectionGeometry,
  parseOsrmLanes,
  VECTOR_CROSS_TRIGGER_METERS,
} from '../engine/junctionEngine';

export interface DemoPreset {
  id: string;
  label: string;
  description: string;
  build: (mode: CrossViewMode, distanceMeters: number, minimal3d: boolean, hudMirrored: boolean, autoZoomLocked: boolean, supports3d: boolean) => AmapJunctionState;
}

export const DEMO_PRESETS: DemoPreset[] = [
  {
    id: 'urban_cross_left',
    label: '市區十字左轉（4車道）',
    description: '對標 AMapModelCross 經典十字路口左轉＋連環次要右轉提示',
    build: (mode, distanceMeters, minimal3d, hudMirrored, autoZoomLocked, supports3d) => {
      const geo = parseOsrmIntersectionGeometry({
        location: [120.6852, 24.1912],
        bearings: [0, 90, 180, 270],
        entry: [true, false, false, true],
        in: 2,
        out: 3,
      });
      const laneInfo = parseOsrmLanes([
        { indications: ['left'], valid: true },
        { indications: ['straight'], valid: false },
        { indications: ['straight'], valid: false },
        { indications: ['right'], valid: false },
      ]);
      const crossView = {
        mode,
        ...geo,
        isRoundabout: false,
        isHighwayRamp: false,
        triggerThresholdMeters: VECTOR_CROSS_TRIGGER_METERS,
        isVisible: false,
      };
      crossView.isVisible = evaluateCrossViewVisibility(mode, distanceMeters, crossView);

      return {
        maneuver: {
          type: 'left',
          distanceMeters,
          nextRoadName: '崇德路三段',
          secondaryManeuver: {
            type: 'right',
            distanceMeters: 95,
            label: '隨後右轉進入環中路',
          },
        },
        laneInfo,
        crossView,
        trafficSignal: null, // 無即時號誌資料 -> 優雅隱藏，不捏造假秒數
        vehicle: {
          speedKmh: 52,
          speedLimitKmh: 50,
          headingDeg: 0,
          coordinate: [120.6852, 24.1912],
        },
        ui: {
          minimal3dMode: minimal3d,
          hudMirrored,
          autoZoomLocked,
          engineSupports3dPitch: supports3d,
        },
      };
    },
  },
  {
    id: 'highway_ramp_exit',
    label: '國道 35° 斜岔出口匝道',
    description: '國道一號中清交流道右偏 35° 下匝道（含出口編號綠標與 3 車道）',
    build: (mode, distanceMeters, minimal3d, hudMirrored, autoZoomLocked, supports3d) => {
      const geo = parseOsrmIntersectionGeometry({
        location: [120.6541, 24.1984],
        bearings: [0, 35, 180],
        entry: [true, true, false],
        in: 2,
        out: 1,
      });
      const laneInfo = parseOsrmLanes([
        { indications: ['straight'], valid: false },
        { indications: ['straight'], valid: false },
        { indications: ['slight right'], valid: true },
      ]);
      const crossView = {
        mode,
        ...geo,
        isRoundabout: false,
        isHighwayRamp: true,
        triggerThresholdMeters: VECTOR_CROSS_TRIGGER_METERS,
        isVisible: false,
      };
      crossView.isVisible = evaluateCrossViewVisibility(mode, distanceMeters, crossView);

      return {
        maneuver: {
          type: 'highway_exit',
          distanceMeters,
          nextRoadName: '中清交流道出口',
          exitRef: '出口 174',
          secondaryManeuver: null,
        },
        laneInfo,
        crossView,
        trafficSignal: null,
        vehicle: {
          speedKmh: 94,
          speedLimitKmh: 90,
          headingDeg: 12,
          coordinate: [120.6541, 24.1984],
        },
        ui: {
          minimal3dMode: minimal3d,
          hudMirrored,
          autoZoomLocked,
          engineSupports3dPitch: supports3d,
        },
      };
    },
  },
  {
    id: 'five_way_star',
    label: '台北五岔星狀複雜路口',
    description: '6 支路真實角度幾何（含斜左 312° 岔路與單行道禁入標示）',
    build: (mode, distanceMeters, minimal3d, hudMirrored, autoZoomLocked, supports3d) => {
      const geo = parseOsrmIntersectionGeometry({
        location: [121.5194, 25.0628],
        bearings: [0, 48, 95, 180, 268, 312],
        entry: [true, true, true, false, false, true],
        in: 3,
        out: 5,
      });
      const laneInfo = parseOsrmLanes([
        { indications: ['slight left'], valid: true },
        { indications: ['straight'], valid: false },
        { indications: ['straight'], valid: false },
        { indications: ['right'], valid: false },
      ]);
      const crossView = {
        mode,
        ...geo,
        isRoundabout: false,
        isHighwayRamp: false,
        triggerThresholdMeters: VECTOR_CROSS_TRIGGER_METERS,
        isVisible: false,
      };
      crossView.isVisible = evaluateCrossViewVisibility(mode, distanceMeters, crossView);

      return {
        maneuver: {
          type: 'slight_left',
          distanceMeters,
          nextRoadName: '承德路三段（10點鐘岔路）',
          secondaryManeuver: null,
        },
        laneInfo,
        crossView,
        trafficSignal: null,
        vehicle: {
          speedKmh: 42,
          speedLimitKmh: 50,
          headingDeg: 355,
          coordinate: [121.5194, 25.0628],
        },
        ui: {
          minimal3dMode: minimal3d,
          hudMirrored,
          autoZoomLocked,
          engineSupports3dPitch: supports3d,
        },
      };
    },
  },
  {
    id: 'roundabout_exit3',
    label: '仁愛圓環（第 3 出口）',
    description: '多出口圓環逆時針繞環軌跡與第 3 出口引導',
    build: (mode, distanceMeters, minimal3d, hudMirrored, autoZoomLocked, supports3d) => {
      const geo = parseOsrmIntersectionGeometry({
        location: [121.5488, 25.0375],
        bearings: [0, 90, 180, 270],
        entry: [true, true, false, true],
        in: 2,
        out: 3,
      });
      const laneInfo = parseOsrmLanes([
        { indications: ['left', 'straight'], valid: true },
        { indications: ['straight'], valid: false },
        { indications: ['right'], valid: false },
      ]);
      const crossView = {
        mode,
        ...geo,
        isRoundabout: true,
        isHighwayRamp: false,
        roundaboutExitNumber: 3,
        triggerThresholdMeters: VECTOR_CROSS_TRIGGER_METERS,
        isVisible: false,
      };
      crossView.isVisible = evaluateCrossViewVisibility(mode, distanceMeters, crossView);

      return {
        maneuver: {
          type: 'roundabout_exit',
          distanceMeters,
          nextRoadName: '仁愛路四段（第 3 出口）',
          secondaryManeuver: null,
        },
        laneInfo,
        crossView,
        trafficSignal: null,
        vehicle: {
          speedKmh: 35,
          speedLimitKmh: 50,
          headingDeg: 90,
          coordinate: [121.5488, 25.0375],
        },
        ui: {
          minimal3dMode: minimal3d,
          hudMirrored,
          autoZoomLocked,
          engineSupports3dPitch: supports3d,
        },
      };
    },
  },
  {
    id: 'no_lane_data_degrade',
    label: '無車道資料（自動降級隱藏藍條）',
    description: '驗證無 turn:lanes 時自動隱藏藍色車道板，絕不渲染空白方框',
    build: (mode, distanceMeters, minimal3d, hudMirrored, autoZoomLocked, supports3d) => {
      const geo = parseOsrmIntersectionGeometry({
        location: [120.6801, 24.1502],
        bearings: [0, 82, 180, 275],
        entry: [true, true, false, true],
        in: 2,
        out: 1,
      });
      const crossView = {
        mode,
        ...geo,
        isRoundabout: false,
        isHighwayRamp: false,
        triggerThresholdMeters: VECTOR_CROSS_TRIGGER_METERS,
        isVisible: false,
      };
      crossView.isVisible = evaluateCrossViewVisibility(mode, distanceMeters, crossView);

      return {
        maneuver: {
          type: 'right',
          distanceMeters,
          nextRoadName: '中正路（無車道標線）',
          secondaryManeuver: null,
        },
        laneInfo: [], // 無車道資料
        crossView,
        trafficSignal: null,
        vehicle: {
          speedKmh: 45,
          speedLimitKmh: 50,
          headingDeg: 0,
          coordinate: [120.6801, 24.1502],
        },
        ui: {
          minimal3dMode: minimal3d,
          hudMirrored,
          autoZoomLocked,
          engineSupports3dPitch: supports3d,
        },
      };
    },
  },
];
