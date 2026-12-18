import { describe, expect, it } from 'vitest';
import {
  computeAutoZoomLevel,
  evaluateCrossViewVisibility,
  getDisplayableTrafficSignal,
  getHudMirrorCssTransform,
  parseOsmTurnLanes,
  parseOsrmIntersectionGeometry,
  parseOsrmLanes,
  resolve3dModeCapability,
  toggleHudMirrorState,
} from '../engine/junctionEngine';
import { DEMO_PRESETS } from '../data/mockScenarios';
import { renderLaneGuidanceBarHtml } from '../components/renderers';

describe('對標高德地圖多模式路口導航核心測試', () => {
  it('1. 路口放大圖 300m 彈出閾值與過彎自動收合驗證', () => {
    const complexCross = {
      bearings: [0, 90, 180, 270],
      isRoundabout: false,
      isHighwayRamp: false,
      triggerThresholdMeters: 300,
    };

    expect(evaluateCrossViewVisibility('vector_model', 350, complexCross)).toBe(false);
    expect(evaluateCrossViewVisibility('vector_model', 300, complexCross)).toBe(true);
    expect(evaluateCrossViewVisibility('vector_model', 78, complexCross)).toBe(true);
    expect(evaluateCrossViewVisibility('vector_model', 0, complexCross)).toBe(false);
    expect(evaluateCrossViewVisibility('none', 120, complexCross)).toBe(false);
  });

  it('2. OSRM intersections[].lanes 與 OSM turn:lanes 車道解析 -> 高亮狀態', () => {
    const osrmLanes = parseOsrmLanes([
      { indications: ['left'], valid: true },
      { indications: ['straight'], valid: false },
      { indications: ['straight', 'right'], valid: false },
    ]);
    expect(osrmLanes).toHaveLength(3);
    expect(osrmLanes[0]).toEqual({ directions: ['left'], recommended: true, isActive: true });
    expect(osrmLanes[1].recommended).toBe(false);

    const osmLanes = parseOsmTurnLanes('left|through|through;right', 'right');
    expect(osmLanes).toHaveLength(3);
    expect(osmLanes[0].recommended).toBe(false);
    expect(osmLanes[2].recommended).toBe(true);
    expect(osmLanes[2].isActive).toBe(true);

    // 無 turn:lanes 資料時自動隱藏藍色車道板（不渲染空白方框）
    expect(parseOsmTurnLanes('', 'left')).toEqual([]);
    expect(renderLaneGuidanceBarHtml([])).toBe('');
  });

  it('3. OSRM bearings[] / entry[] 轉車頭向上相對角度幾何', () => {
    const geo = parseOsrmIntersectionGeometry({
      location: [120.685, 24.191],
      bearings: [90, 135, 270, 0],
      entry: [true, true, false, true],
      in: 2, // 從 270° (西) 進入，表示車輛朝東 (90°) 行駛
      out: 1, // 駛向 135° (右前 45°)
    });
    expect(geo.enterBearing).toBe(180);
    expect(geo.exitBearing).toBe(45);
    expect(geo.bearings).toEqual([0, 45, 180, 270]);
  });

  it('4. HUD 鏡像投影切換 (CSS transform: scaleY(-1))', () => {
    const baseState = DEMO_PRESETS[0].build('hud', 120, false, false, false, true);
    expect(baseState.ui.hudMirrored).toBe(false);
    expect(getHudMirrorCssTransform(baseState.ui.hudMirrored)).toBe('none');

    const mirrored = toggleHudMirrorState(baseState);
    expect(mirrored.ui.hudMirrored).toBe(true);
    expect(getHudMirrorCssTransform(mirrored.ui.hudMirrored)).toBe('scaleY(-1)');
  });

  it('5. AutoZoom (<= 200m 放大 / 視角鎖定) + 3D 降級 + 誠實號誌隱藏', () => {
    const zoomed = computeAutoZoomLevel(120, false, 16.0, 18.2, 16.0);
    expect(zoomed.isZoomedIn).toBe(true);
    expect(zoomed.zoom).toBeGreaterThan(17.0);

    const locked = computeAutoZoomLevel(80, true, 16.0, 18.2, 15.5);
    expect(locked.isZoomedIn).toBe(false);
    expect(locked.zoom).toBe(15.5);

    const degraded2d = resolve3dModeCapability(false, false);
    expect(degraded2d.targetPitchDeg).toBe(0);
    expect(degraded2d.show3dBuildings).toBe(false);

    const noLiveSignalState = DEMO_PRESETS[0].build('vector_model', 120, false, false, false, true);
    expect(getDisplayableTrafficSignal(noLiveSignalState)).toBeNull();
  });
});
