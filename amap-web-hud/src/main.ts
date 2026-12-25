import 'maplibre-gl/dist/maplibre-gl.css';
import './style.css';
import type { CrossViewMode } from './types/amapJunction';
import { DEMO_PRESETS } from './data/mockScenarios';
import {
  renderArOverlayHtml,
  renderHudOverlayModeHtml,
  renderLane3dHudBadgeHtml,
  renderTopTurnBannerHtml,
  renderVectorCrossModalHtml,
} from './components/renderers';
import { MapEngineAdapter } from './map/MapEngineAdapter';

const appRoot = document.getElementById('app');
if (!appRoot) {
  throw new Error('找不到 #app 掛載節點');
}

appRoot.innerHTML = `
  <div class="app-shell">
    <div id="map-container"></div>
    <div id="top-overlay" class="top-overlay-stack"></div>
    <div id="cross-modal-anchor" class="cross-modal-anchor"></div>
    <div id="hud-overlay-host"></div>
    <div id="ar-stage-host" style="display:none" class="ar-stage">
      <video id="ar-video" class="ar-video" autoplay playsinline muted></video>
      <div id="ar-overlay-content"></div>
    </div>
    <div id="debug-dock" class="debug-dock"></div>
  </div>
`;

const mapContainer = document.getElementById('map-container')!;
const topOverlayEl = document.getElementById('top-overlay')!;
const crossAnchorEl = document.getElementById('cross-modal-anchor')!;
const hudHostEl = document.getElementById('hud-overlay-host')!;
const arStageEl = document.getElementById('ar-stage-host')!;
const arVideoEl = document.getElementById('ar-video') as HTMLVideoElement;
const arOverlayEl = document.getElementById('ar-overlay-content')!;
const debugDockEl = document.getElementById('debug-dock')!;

const mapEngine = new MapEngineAdapter(mapContainer);

let currentMode: CrossViewMode = 'vector_model';
let currentPresetId = DEMO_PRESETS[0].id;
let distanceMeters = 140;
let minimal3dMode = false;
let hudMirrored = false;
let autoZoomLocked = false;
let arStream: MediaStream | null = null;
let arCameraStatus = '尚未啟動後置鏡頭';

async function syncArCamera(active: boolean): Promise<void> {
  if (!active) {
    if (arStream) {
      arStream.getTracks().forEach((t) => t.stop());
      arStream = null;
    }
    arVideoEl.srcObject = null;
    return;
  }

  if (arStream) return;

  if (!navigator.mediaDevices || typeof navigator.mediaDevices.getUserMedia !== 'function') {
    arCameraStatus = '桌面/瀏覽器不支援鏡頭，已自動降級為 AR 模擬透視視圖';
    render();
    return;
  }

  try {
    arStream = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: { ideal: 'environment' } },
      audio: false,
    });
    arVideoEl.srcObject = arStream;
    arCameraStatus = 'AR 後置鏡頭實景啟用中';
  } catch {
    arCameraStatus = '未取得鏡頭權限，已自動降級為 AR 模擬透視視圖';
  }
  render();
}

function getCurrentState() {
  const preset = DEMO_PRESETS.find((p) => p.id === currentPresetId) ?? DEMO_PRESETS[0];
  return preset.build(
    currentMode,
    distanceMeters,
    minimal3dMode,
    hudMirrored,
    autoZoomLocked,
    mapEngine.supports3dPitch
  );
}

function render(): void {
  const state = getCurrentState();
  mapEngine.syncState(state);

  const showTopBanner = state.crossView.mode !== 'hud' && state.crossView.mode !== 'ar';
  topOverlayEl.innerHTML = showTopBanner
    ? `${renderTopTurnBannerHtml(state)}${renderLane3dHudBadgeHtml(state)}`
    : '';

  crossAnchorEl.innerHTML = renderVectorCrossModalHtml(state);
  hudHostEl.innerHTML = renderHudOverlayModeHtml(state);

  if (state.crossView.mode === 'ar') {
    arStageEl.style.display = 'block';
    arOverlayEl.innerHTML = renderArOverlayHtml(state, arCameraStatus);
  } else {
    arStageEl.style.display = 'none';
    arOverlayEl.innerHTML = '';
  }

  renderDebugDock(state.crossView.isVisible);
}

function renderDebugDock(isModalVisible: boolean): void {
  const modes: { id: CrossViewMode; label: string }[] = [
    { id: 'none', label: '1. 常駐看板' },
    { id: 'vector_model', label: '2. 矢量放大圖' },
    { id: '3d_lane', label: '3. 3D車道級' },
    { id: 'hud', label: '4. 全黑HUD' },
    { id: 'ar', label: '5. AR實景' },
  ];

  const modeBtns = modes
    .map(
      (m) =>
        `<button class="dock-btn ${currentMode === m.id ? 'active' : ''}" data-mode="${m.id}">${m.label}</button>`
    )
    .join('');

  const presetOptions = DEMO_PRESETS.map(
    (p) => `<option value="${p.id}" ${p.id === currentPresetId ? 'selected' : ''}>${p.label}</option>`
  ).join('');

  debugDockEl.innerHTML = `
    <div class="dock-row">
      ${modeBtns}
    </div>
    <div class="dock-row">
      <select id="preset-select" class="dock-select">${presetOptions}</select>
      <button id="btn-minimal-3d" class="dock-btn ${minimal3dMode ? 'toggle-on' : ''}">極簡模式：${minimal3dMode ? '開' : '關'}</button>
      <button id="btn-hud-mirror" class="dock-btn ${hudMirrored ? 'toggle-on' : ''}">HUD鏡像：${hudMirrored ? '開' : '關'}</button>
      <button id="btn-lock-zoom" class="dock-btn ${autoZoomLocked ? 'toggle-on' : ''}">鎖定比例尺：${autoZoomLocked ? '開' : '關'}</button>
    </div>
    <div class="dock-row">
      <label class="dock-slider-wrap">
        <span>距路口 <strong>${distanceMeters}m</strong>（${isModalVisible ? '已觸發顯示' : '已自動收合'}）</span>
        <input id="dist-slider" type="range" min="0" max="420" step="10" value="${distanceMeters}" />
      </label>
    </div>
  `;

  debugDockEl.querySelectorAll<HTMLButtonElement>('[data-mode]').forEach((btn) => {
    btn.addEventListener('click', () => {
      currentMode = btn.dataset.mode as CrossViewMode;
      void syncArCamera(currentMode === 'ar');
      render();
    });
  });

  document.getElementById('preset-select')?.addEventListener('change', (e) => {
    currentPresetId = (e.target as HTMLSelectElement).value;
    render();
  });

  document.getElementById('btn-minimal-3d')?.addEventListener('click', () => {
    minimal3dMode = !minimal3dMode;
    render();
  });

  document.getElementById('btn-hud-mirror')?.addEventListener('click', () => {
    hudMirrored = !hudMirrored;
    render();
  });

  document.getElementById('btn-lock-zoom')?.addEventListener('click', () => {
    autoZoomLocked = !autoZoomLocked;
    render();
  });

  document.getElementById('dist-slider')?.addEventListener('input', (e) => {
    distanceMeters = Number((e.target as HTMLInputElement).value);
    const state = getCurrentState();
    mapEngine.syncState(state);
    const showTopBanner = state.crossView.mode !== 'hud' && state.crossView.mode !== 'ar';
    topOverlayEl.innerHTML = showTopBanner
      ? `${renderTopTurnBannerHtml(state)}${renderLane3dHudBadgeHtml(state)}`
      : '';
    crossAnchorEl.innerHTML = renderVectorCrossModalHtml(state);
    hudHostEl.innerHTML = renderHudOverlayModeHtml(state);
    if (state.crossView.mode === 'ar') {
      arOverlayEl.innerHTML = renderArOverlayHtml(state, arCameraStatus);
    }
    const labelSpan = debugDockEl.querySelector('.dock-slider-wrap span');
    if (labelSpan) {
      labelSpan.innerHTML = `距路口 <strong>${distanceMeters}m</strong>（${state.crossView.isVisible ? '已觸發顯示' : '已自動收合'}）`;
    }
  });
}

render();
