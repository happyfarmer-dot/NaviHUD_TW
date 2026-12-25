import type {
  AmapJunctionState,
  LaneDirection,
  LaneInfoItem,
  ManeuverIconType,
} from '../types/amapJunction';
import {
  getDisplayableTrafficSignal,
  getHudMirrorCssTransform,
  resolve3dModeCapability,
  shouldShowSecondaryManeuver,
} from '../engine/junctionEngine';

export function getManeuverGlyph(type: ManeuverIconType): string {
  switch (type) {
    case 'left':
    case 'sharp_left':
      return '↰';
    case 'right':
    case 'sharp_right':
      return '↱';
    case 'slight_left':
    case 'merge_left':
      return '↖';
    case 'slight_right':
    case 'merge_right':
    case 'highway_exit':
      return '↗';
    case 'uturn':
      return '↶';
    case 'roundabout_enter':
    case 'roundabout_exit':
      return '↻';
    default:
      return '↑';
  }
}

export function getLaneDirectionGlyph(dir: LaneDirection): string {
  switch (dir) {
    case 'left':
    case 'sharp_left':
      return '↰';
    case 'right':
    case 'sharp_right':
      return '↱';
    case 'slight_left':
      return '↖';
    case 'slight_right':
      return '↗';
    case 'uturn':
      return '↶';
    default:
      return '↑';
  }
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

/**
 * 元件 1：常駐頂部轉向看板 (`TopTurnBanner`) + 藍色車道引導板 (`LaneGuidanceBar`)
 */
export function renderTopTurnBannerHtml(state: AmapJunctionState): string {
  const { maneuver, laneInfo } = state;
  const isExit = maneuver.type === 'highway_exit' || Boolean(maneuver.exitRef);
  const distText = maneuver.distanceMeters > 0 ? `${maneuver.distanceMeters}` : '直行';
  const unitText = maneuver.distanceMeters > 0 ? '公尺後' : '';
  const secondaryHtml = shouldShowSecondaryManeuver(state) && maneuver.secondaryManeuver
    ? `<div class="secondary-pill">接著 ${getManeuverGlyph(maneuver.secondaryManeuver.type)} ${escapeHtml(maneuver.secondaryManeuver.label)}</div>`
    : '';
  const liveSignal = getDisplayableTrafficSignal(state);
  const signalHtml = liveSignal
    ? `<div class="signal-pill signal-${liveSignal.phase}">🚦 ${liveSignal.remainingSeconds ? `${liveSignal.remainingSeconds}秒` : escapeHtml(liveSignal.phase)}</div>`
    : '';

  return `
    <div class="top-turn-banner">
      <div class="maneuver-badge ${isExit ? 'exit-green' : ''}">
        <span class="maneuver-arrow">${getManeuverGlyph(maneuver.type)}</span>
        ${isExit ? `<span class="exit-tag">${escapeHtml(maneuver.exitRef || '出口')}</span>` : ''}
      </div>
      <div class="maneuver-body">
        <div class="maneuver-distance-row">
          <span class="dist-num">${distText}</span>
          <span class="dist-unit">${unitText}</span>
          ${secondaryHtml}
          ${signalHtml}
        </div>
        <div class="road-name"><span class="road-prefix">進入</span> ${escapeHtml(maneuver.nextRoadName)}</div>
      </div>
    </div>
    ${renderLaneGuidanceBarHtml(laneInfo)}
  `;
}

/**
 * 藍色車道引導板 (`LaneGuidanceBar`)：
 * 自主降級規則：當 `laneInfo` 為空陣列時回傳空字串，絕不渲染空白方框！
 */
export function renderLaneGuidanceBarHtml(laneInfo: LaneInfoItem[]): string {
  if (!laneInfo || laneInfo.length === 0) return '';
  const cells = laneInfo
    .map((lane) => {
      const glyphs = lane.directions.map(getLaneDirectionGlyph).join('');
      const cls = lane.recommended || lane.isActive ? 'lane-cell active' : 'lane-cell dimmed';
      return `<div class="${cls}" aria-label="${lane.recommended ? '建議車道' : '非建議車道'}">${glyphs}</div>`;
    })
    .join('');
  return `<div class="lane-guidance-bar" role="region" aria-label="車道引導">${cells}</div>`;
}

/**
 * 元件 3：主動彈出 2D 矢量／模型路口放大圖 (`VectorCrossModal` — 對標 AMapModelCross)
 * 依真實 `bearings[]` / `entry[]` / `exitBearing` 即時繪製 SVG 簡化路口模型圖 + 黃色漸層大箭頭 + 內嵌藍色車道板 + 進度條
 */
export function renderVectorCrossModalHtml(state: AmapJunctionState): string {
  const { crossView, maneuver, laneInfo } = state;
  if (!crossView.isVisible || crossView.mode !== 'vector_model') return '';

  const W = 380;
  const H = 250;
  const cx = W / 2;
  const cy = H * 0.44;
  const armLen = 175;
  const approachW = 74;
  const otherW = 54;

  let roadOutlineSvg = '';
  let roadAsphaltSvg = '';
  let roadDetailsSvg = '';
  let yellowArrowSvg = '';

  if (crossView.isRoundabout) {
    const outerR = 64;
    const innerR = 30;
    const armAngles = [0, 90, 180, 270];
    for (const deg of armAngles) {
      const rad = ((deg - 90) * Math.PI) / 180;
      const ex = cx + armLen * Math.cos(rad);
      const ey = cy + armLen * Math.sin(rad);
      roadOutlineSvg += `<line x1="${cx}" y1="${cy}" x2="${ex}" y2="${ey}" stroke="#e2e8f0" stroke-width="${otherW + 4}" />`;
      roadAsphaltSvg += `<line x1="${cx}" y1="${cy}" x2="${ex}" y2="${ey}" stroke="#334155" stroke-width="${otherW}" />`;
    }
    roadAsphaltSvg += `
      <circle cx="${cx}" cy="${cy}" r="${outerR}" fill="#334155" stroke="#ffffff" stroke-width="2.5" />
      <circle cx="${cx}" cy="${cy}" r="${(outerR + innerR) / 2}" fill="none" stroke="#cbd5e1" stroke-width="1.5" stroke-dasharray="8 6" />
      <circle cx="${cx}" cy="${cy}" r="${innerR}" fill="#15803d" stroke="#cbd5e1" stroke-width="2.5" />
      <text x="${cx}" y="${cy + 5}" fill="#ffffff" font-size="13" font-weight="700" text-anchor="middle">第${crossView.roundaboutExitNumber ?? 2}出口</text>
    `;
    const trackR = (outerR + innerR) / 2;
    yellowArrowSvg = `
      <path d="M ${cx + 8} ${H - 38} L ${cx + 8} ${cy + trackR} A ${trackR} ${trackR} 0 1 0 ${cx - trackR} ${cy} L ${cx - outerR - 36} ${cy}"
            fill="none" stroke="#0f172a" stroke-width="15" stroke-linecap="round" stroke-linejoin="round" />
      <path d="M ${cx + 8} ${H - 38} L ${cx + 8} ${cy + trackR} A ${trackR} ${trackR} 0 1 0 ${cx - trackR} ${cy} L ${cx - outerR - 36} ${cy}"
            fill="none" stroke="url(#amapYellowGrad)" stroke-width="10" stroke-linecap="round" stroke-linejoin="round" marker-end="url(#amapArrowHead)" />
    `;
  } else {
    const bearings = crossView.bearings.length >= 2 ? crossView.bearings : [0, 90, 180, 270];
    bearings.forEach((deg, idx) => {
      const rad = ((deg - 90) * Math.PI) / 180;
      const dx = Math.cos(rad);
      const dy = Math.sin(rad);
      const ex = cx + armLen * dx;
      const ey = cy + armLen * dy;
      const isApproach = Math.abs(deg - crossView.enterBearing) <= 20;
      const canEnter = crossView.entry[idx] ?? true;
      const w = isApproach ? approachW : otherW;

      roadOutlineSvg += `<line x1="${cx}" y1="${cy}" x2="${ex}" y2="${ey}" stroke="#ffffff" stroke-width="${w + 4}" />`;
      roadAsphaltSvg += `<line x1="${cx}" y1="${cy}" x2="${ex}" y2="${ey}" stroke="${canEnter || isApproach ? '#334155' : '#263244'}" stroke-width="${w}" />`;

      if (!isApproach) {
        const px = -dy;
        const py = dx;
        const sd = approachW * 0.62;
        if (canEnter) {
          roadDetailsSvg += `
            <line x1="${cx + dx * sd + px * 2.5}" y1="${cy + dy * sd + py * 2.5}" x2="${ex + px * 2.5}" y2="${ey + py * 2.5}" stroke="#facc15" stroke-width="1.6" />
            <line x1="${cx + dx * sd - px * 2.5}" y1="${cy + dy * sd - py * 2.5}" x2="${ex - px * 2.5}" y2="${ey - py * 2.5}" stroke="#facc15" stroke-width="1.6" />
          `;
        } else {
          const bx = cx + dx * (sd + 10);
          const by = cy + dy * (sd + 10);
          roadDetailsSvg += `<line x1="${bx - px * 16}" y1="${by - py * 16}" x2="${bx + px * 16}" y2="${by + py * 16}" stroke="#ef4444" stroke-width="4" stroke-linecap="round" />`;
        }
      }
    });

    roadAsphaltSvg += `<circle cx="${cx}" cy="${cy}" r="${approachW * 0.56}" fill="#334155" />`;

    // 進場車道分隔虛線
    const lanesCount = Math.max(2, laneInfo.length || 3);
    const leftEdge = cx - approachW / 2;
    const laneW = approachW / lanesCount;
    const stopY = cy + approachW * 0.52;
    for (let i = 1; i < lanesCount; i++) {
      const lx = leftEdge + i * laneW;
      roadDetailsSvg += `<line x1="${lx}" y1="${stopY + 8}" x2="${lx}" y2="${H}" stroke="#e2e8f0" stroke-width="1.5" stroke-dasharray="8 6" />`;
    }

    // 醒目黃色漸層轉向引導箭頭（自推薦車道滑入 exitBearing）
    const recIdx = Math.max(0, laneInfo.findIndex((l) => l.recommended));
    const startX = laneInfo.length > 0 ? leftEdge + (recIdx + 0.5) * laneW : cx;
    const exitRad = ((crossView.exitBearing - 90) * Math.PI) / 180;
    const endX = cx + 96 * Math.cos(exitRad);
    const endY = cy + 96 * Math.sin(exitRad);
    yellowArrowSvg = `
      <path d="M ${startX} ${H - 34} Q ${cx} ${cy} ${endX} ${endY}"
            fill="none" stroke="#0f172a" stroke-width="15" stroke-linecap="round" />
      <path d="M ${startX} ${H - 34} Q ${cx} ${cy} ${endX} ${endY}"
            fill="none" stroke="url(#amapYellowGrad)" stroke-width="10" stroke-linecap="round" marker-end="url(#amapArrowHead)" />
    `;
  }

  const ratio = Math.max(0.05, Math.min(1, maneuver.distanceMeters / (crossView.triggerThresholdMeters || 300)));
  const barColor = maneuver.distanceMeters <= 80 ? '#ff1744' : maneuver.distanceMeters <= 180 ? '#facc15' : '#38bdf8';

  return `
    <div class="vector-cross-modal" role="dialog" aria-label="矢量路口放大圖">
      <div class="vc-header">
        <span class="vc-title">${maneuver.distanceMeters}m • ${maneuver.nextRoadName}</span>
        <span class="vc-badge">AMapModelCross 真實幾何 (${crossView.bearings.length}岔路)</span>
      </div>
      <svg class="vc-svg" viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMid slice">
        <defs>
          <linearGradient id="amapYellowGrad" x1="0%" y1="100%" x2="100%" y2="0%">
            <stop offset="0%" stop-color="#fef08a" />
            <stop offset="60%" stop-color="#facc15" />
            <stop offset="100%" stop-color="#f59e0b" />
          </linearGradient>
          <marker id="amapArrowHead" viewBox="0 0 12 12" refX="7" refY="6" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
            <path d="M 0 1 L 11 6 L 0 11 z" fill="#facc15" stroke="#0f172a" stroke-width="1.2" />
          </marker>
        </defs>
        <rect x="0" y="0" width="${W}" height="${H}" fill="#1e293b" />
        <rect x="10" y="10" width="110" height="72" rx="6" fill="#263346" />
        <rect x="${W - 120}" y="10" width="110" height="72" rx="6" fill="#263346" />
        ${roadOutlineSvg}
        ${roadAsphaltSvg}
        ${roadDetailsSvg}
        ${yellowArrowSvg}
      </svg>
      <div class="vc-footer">
        ${renderLaneGuidanceBarHtml(laneInfo)}
        <div class="vc-progress-track">
          <div class="vc-progress-fill" style="width:${(ratio * 100).toFixed(1)}%;background:${barColor}"></div>
        </div>
      </div>
    </div>
  `;
}

/**
 * 元件 4：3D 車道級沉浸視角資訊條（含極簡模式開關與 2D 降級能力提示）
 */
export function renderLane3dHudBadgeHtml(state: AmapJunctionState): string {
  if (state.crossView.mode !== '3d_lane') return '';
  const cap = resolve3dModeCapability(state.ui.engineSupports3dPitch, state.ui.minimal3dMode);
  return `
    <div class="lane3d-status-bar">
      <span>🧭 ${cap.modeLabel}</span>
      <span class="lane3d-speed-chip">速限 ${state.vehicle.speedLimitKmh} km/h</span>
    </div>
  `;
}

/**
 * 元件 5：HUD 抬頭顯示模式 (`HudOverlayMode`) — 全黑高對比 + 鏡像投影 (`scaleY(-1)`)
 */
export function renderHudOverlayModeHtml(state: AmapJunctionState): string {
  if (state.crossView.mode !== 'hud') return '';
  const isOverspeed = state.vehicle.speedKmh > state.vehicle.speedLimitKmh;
  const transformCss = getHudMirrorCssTransform(state.ui.hudMirrored);

  return `
    <div class="hud-fullscreen-overlay">
      <div class="hud-mirror-surface" style="transform:${transformCss}">
        <div class="hud-arrow ${isOverspeed ? 'overspeed' : ''}">${getManeuverGlyph(state.maneuver.type)}</div>
        <div class="hud-center">
          <div class="hud-distance">${state.maneuver.distanceMeters > 0 ? `${state.maneuver.distanceMeters} m` : '直行巡航'}</div>
          <div class="hud-road">${state.maneuver.nextRoadName}</div>
        </div>
        <div class="hud-speed-block">
          <div class="hud-speed ${isOverspeed ? 'overspeed' : ''}">${state.vehicle.speedKmh}</div>
          <div class="hud-limit-tag">${isOverspeed ? `⚠ 超速！限速 ${state.vehicle.speedLimitKmh}` : `km/h • 限速 ${state.vehicle.speedLimitKmh}`}</div>
        </div>
      </div>
      <div class="hud-bottom-hint">
        ${state.ui.hudMirrored ? '前擋風玻璃鏡像投影模式（CSS transform: scaleY(-1)）' : '全黑高對比 HUD 抬頭顯示模式'}
      </div>
    </div>
  `;
}

/**
 * 元件 6：AR 實景導航模式 (`ArNavigationMode`) 3D 透視覆蓋層
 */
export function renderArOverlayHtml(state: AmapJunctionState, cameraStatusText: string): string {
  if (state.crossView.mode !== 'ar') return '';
  const bend = state.maneuver.type.includes('right') || state.maneuver.type === 'highway_exit'
    ? 'rotateY(22deg) skewX(-16deg)'
    : state.maneuver.type.includes('left')
      ? 'rotateY(-22deg) skewX(16deg)'
      : 'rotateX(58deg)';

  return `
    <div class="ar-hud-layer">
      <div class="ar-top-badge">📷 ${cameraStatusText}</div>
      <div class="ar-turn-pill">
        <span class="ar-turn-dist">${state.maneuver.distanceMeters}公尺後</span>
        <span class="ar-turn-glyph">${getManeuverGlyph(state.maneuver.type)}</span>
        <span class="ar-turn-road">${state.maneuver.nextRoadName}</span>
      </div>
      <div class="ar-chevron-stage">
        <div class="ar-chevrons" style="transform: perspective(360px) rotateX(55deg) ${bend}">
          <div class="ar-chev">▲</div>
          <div class="ar-chev">▲</div>
          <div class="ar-chev">▲</div>
        </div>
      </div>
      <div class="ar-speed-readout">
        <span class="ar-speed-val">${state.vehicle.speedKmh}</span>
        <span class="ar-speed-unit">KM/H</span>
      </div>
    </div>
  `;
}
