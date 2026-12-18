import maplibregl from 'maplibre-gl';
import type { AmapJunctionState } from '../types/amapJunction';
import { computeAutoZoomLevel, resolve3dModeCapability } from '../engine/junctionEngine';

/**
 * 開源免費 MapLibre GL 地圖引擎配接器 (`MapEngineAdapter`)
 * - 使用免費公開 OSM 瓦片（零付費 API Key）
 * - 支援 `IntersectionArrowLayer`（路徑轉折點高對比轉向箭頭覆蓋層）
 * - 支援 `AutoZoom`（距離轉彎點 <= 200m 自動平滑放大，過彎還原，含視角鎖定開關）
 * - 支援 `LaneLevel3DMode`（pitch: 60°、車頭向上 bearing、多車道翡翠綠/藍高亮色帶、3D 擠出建築與極簡模式開關）
 * - 若 WebGL 不支援 3D pitch，自動優雅降級為「2D 增強放大模式 + 寬幅車道高亮線」不報錯崩潰
 */
export class MapEngineAdapter {
  private map: maplibregl.Map | null = null;
  private isReady = false;
  public supports3dPitch = false;

  constructor(private readonly container: HTMLElement) {
    this.initMap();
  }

  private initMap(): void {
    try {
      const style: maplibregl.StyleSpecification = {
        version: 8,
        sources: {
          osm: {
            type: 'raster',
            tiles: ['https://tile.openstreetmap.org/{z}/{x}/{y}.png'],
            tileSize: 256,
            attribution: '© OpenStreetMap contributors',
          },
        },
        layers: [
          {
            id: 'osm-basemap',
            type: 'raster',
            source: 'osm',
          },
        ],
      };

      this.map = new maplibregl.Map({
        container: this.container,
        style,
        center: [120.6852, 24.1912],
        zoom: 16,
        pitch: 0,
        bearing: 0,
      });

      this.supports3dPitch = true;

      this.map.on('load', () => {
        this.isReady = true;
        this.ensureNavigationLayers();
      });
    } catch {
      // 無 WebGL 或純 2D 環境時優雅降級，避免崩潰
      this.supports3dPitch = false;
      this.map = null;
      this.container.innerHTML = `
        <div class="fallback-2d-map">
          <div class="fallback-2d-road"></div>
          <div class="fallback-2d-lane-highlight"></div>
          <div class="fallback-2d-badge">2D 增強放大模式（無 WebGL 降級畫布）</div>
        </div>
      `;
    }
  }

  private ensureNavigationLayers(): void {
    const map = this.map;
    if (!map) return;

    if (!map.getSource('route-ribbon')) {
      map.addSource('route-ribbon', {
        type: 'geojson',
        data: this.buildRouteGeoJson([120.6852, 24.1912], 0, 270),
      });
    }

    if (!map.getLayer('route-lane-glow')) {
      map.addLayer({
        id: 'route-lane-glow',
        type: 'line',
        source: 'route-ribbon',
        layout: { 'line-join': 'round', 'line-cap': 'round' },
        paint: {
          'line-color': '#10b981',
          'line-width': 12,
          'line-opacity': 0.9,
        },
      });
    }

    if (!map.getLayer('intersection-arrow-layer')) {
      map.addLayer({
        id: 'intersection-arrow-layer',
        type: 'symbol',
        source: 'route-ribbon',
        layout: {
          'symbol-placement': 'line-center',
          'text-field': '➤',
          'text-size': 22,
          'text-keep-upright': false,
        },
        paint: {
          'text-color': '#facc15',
          'text-halo-color': '#0f172a',
          'text-halo-width': 2,
        },
      });
    }

    // 示範性 3D 建築物擠出圖層（供極簡模式一鍵隱藏/顯示）
    if (!map.getSource('mock-3d-buildings')) {
      map.addSource('mock-3d-buildings', {
        type: 'geojson',
        data: this.buildMock3dBuildingsGeoJson([120.6852, 24.1912]),
      });
    }
    if (!map.getLayer('mock-3d-buildings-extrusion')) {
      map.addLayer({
        id: 'mock-3d-buildings-extrusion',
        type: 'fill-extrusion',
        source: 'mock-3d-buildings',
        paint: {
          'fill-extrusion-color': '#64748b',
          'fill-extrusion-height': ['get', 'height'],
          'fill-extrusion-base': 0,
          'fill-extrusion-opacity': 0.68,
        },
      });
    }
  }

  public syncState(state: AmapJunctionState): void {
    const map = this.map;
    if (!map || !this.isReady) return;

    const currentZoom = map.getZoom();
    const { zoom } = computeAutoZoomLevel(
      state.maneuver.distanceMeters,
      state.ui.autoZoomLocked,
      16.0,
      18.2,
      currentZoom
    );

    const is3d = state.crossView.mode === '3d_lane';
    const cap = resolve3dModeCapability(this.supports3dPitch, state.ui.minimal3dMode);

    map.easeTo({
      center: state.vehicle.coordinate,
      zoom: is3d ? Math.max(zoom, 17.6) : zoom,
      pitch: is3d ? cap.targetPitchDeg : 0,
      bearing: is3d ? state.vehicle.headingDeg : 0,
      duration: 450,
    });

    const src = map.getSource('route-ribbon') as maplibregl.GeoJSONSource | undefined;
    src?.setData(
      this.buildRouteGeoJson(state.vehicle.coordinate, state.vehicle.headingDeg, state.crossView.exitBearing)
    );

    const bldSrc = map.getSource('mock-3d-buildings') as maplibregl.GeoJSONSource | undefined;
    bldSrc?.setData(this.buildMock3dBuildingsGeoJson(state.vehicle.coordinate));

    if (map.getLayer('route-lane-glow')) {
      map.setPaintProperty('route-lane-glow', 'line-width', is3d ? cap.laneRibbonWidthPx : 8);
      map.setPaintProperty('route-lane-glow', 'line-color', is3d ? '#10b981' : '#38bdf8');
    }

    if (map.getLayer('mock-3d-buildings-extrusion')) {
      map.setLayoutProperty(
        'mock-3d-buildings-extrusion',
        'visibility',
        is3d && cap.show3dBuildings ? 'visible' : 'none'
      );
    }

    if (map.getLayer('osm-basemap')) {
      map.setPaintProperty('osm-basemap', 'raster-opacity', is3d && state.ui.minimal3dMode ? 0.25 : 1.0);
    }
  }

  private buildRouteGeoJson(center: [number, number], headingDeg: number, exitRelativeDeg: number): GeoJSON.FeatureCollection {
    const [lng, lat] = center;
    const d = 0.0014;
    const inRad = ((headingDeg + 180) * Math.PI) / 180;
    const outRad = ((headingDeg + exitRelativeDeg) * Math.PI) / 180;
    const start: [number, number] = [lng + d * Math.sin(inRad), lat + d * Math.cos(inRad)];
    const end: [number, number] = [lng + d * Math.sin(outRad), lat + d * Math.cos(outRad)];

    return {
      type: 'FeatureCollection',
      features: [
        {
          type: 'Feature',
          properties: {},
          geometry: {
            type: 'LineString',
            coordinates: [start, center, end],
          },
        },
      ],
    };
  }

  private buildMock3dBuildingsGeoJson(center: [number, number]): GeoJSON.FeatureCollection {
    const [lng, lat] = center;
    const makeBox = (dx: number, dy: number, s: number, height: number): GeoJSON.Feature => ({
      type: 'Feature',
      properties: { height },
      geometry: {
        type: 'Polygon',
        coordinates: [[
          [lng + dx, lat + dy],
          [lng + dx + s, lat + dy],
          [lng + dx + s, lat + dy + s],
          [lng + dx, lat + dy + s],
          [lng + dx, lat + dy],
        ]],
      },
    });

    return {
      type: 'FeatureCollection',
      features: [
        makeBox(-0.0009, 0.0003, 0.0004, 34),
        makeBox(0.0005, 0.0004, 0.00045, 48),
        makeBox(-0.0008, -0.0007, 0.00035, 26),
        makeBox(0.0004, -0.0006, 0.0004, 42),
      ],
    };
  }
}
