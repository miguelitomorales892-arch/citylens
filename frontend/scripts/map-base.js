// 只在切换到地图时加载 Leaflet 和本地杭州矢量数据，浏览器不向外部地图服务传坐标。
import "../vendor/leaflet/leaflet.js";

const credits = '<a href="https://openfreemap.org/" target="_blank" rel="noreferrer">OpenFreeMap</a> ' +
  '<a href="https://openmaptiles.org/" target="_blank" rel="noreferrer">© OpenMapTiles</a> ' +
  '<a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noreferrer">© OpenStreetMap</a>';
const layers = new Map();
const bounds = {
  14: [13658, 6744, 13662, 6747],
  12: [3413, 1685, 3416, 1687],
  10: [852, 420, 854, 422],
};

function region({ x, y, z }) {
  for (const level of [14, 12, 10]) {
    if (level > z) continue;
    const scale = 2 ** (z - level);
    const a = Math.floor(x / scale), b = Math.floor(y / scale);
    const [west, north, east, south] = bounds[level];
    if (a >= west && a <= east && b >= north && b <= south) {
      return { level, key: a + "-" + b, scale, dx: (x - a * scale) * 256, dy: (y - b * scale) * 256 };
    }
  }
}

function load(level) {
  if (!layers.has(level)) {
    const result = fetch("/assets/map/" + level + ".json").then(response => {
      if (!response.ok) throw new Error("底图暂时无法加载");
      return response.json();
    }).catch(error => { layers.delete(level); throw error; });
    layers.set(level, result);
  }
  return layers.get(level);
}

function draw(ctx, rows, { scale, dx, dy }, zoom) {
  // 矢量瓦片坐标范围 0–4096，使用同一套 Web Mercator 投影绘制各级子瓦片。
  const x = v => v * scale / 16 - dx, y = v => v * scale / 16 - dy;
  const unit = Math.min(2.6, Math.max(.65, 1.35 ** (zoom - 15)));
  ctx.fillStyle = "#edf0f4";
  ctx.fillRect(0, 0, 256, 256);
  ctx.lineCap = ctx.lineJoin = "round";
  function paint(key, color, width = 0) {
    if (!rows[key]) return;
    ctx.beginPath();
    for (const line of rows[key]) {
      ctx.moveTo(x(line[0]), y(line[1]));
      for (let i = 2; i < line.length; i += 2) ctx.lineTo(x(line[i]), y(line[i + 1]));
    }
    if (width) {
      ctx.strokeStyle = color;
      ctx.lineWidth = width * unit;
      ctx.stroke();
    } else {
      ctx.fillStyle = color;
      ctx.fill();
    }
  }
  paint("green", "#cfe8d4");
  paint("water", "#b6daf3");
  paint("river", "#b6daf3", 4);
  ctx.setLineDash([4, 6]);
  paint("ferry", "#8abada", 1.1);
  ctx.setLineDash([]);
  paint("walk", "#ffffff", 1.45);
  paint("street", "#dfe3ea", 5.2);
  paint("main", "#e2d9c7", 8);
  paint("street", "#fff", 4);
  paint("main", "#fff4d9", 6.2);

  const boxes = [];
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  for (const [rank, name, a, b, angle] of rows.labels || []) {
    if (rank === 3 && zoom < 15) continue;
    const left = x(a), top = y(b);
    const vertical = Math.abs(angle) > 50 && Math.abs(angle) < 130;
    const length = name.length * 6.5 + 4;
    const w = vertical ? 8 : length, h = vertical ? length : 8;
    if (left < w || left > 256 - w || top < h || top > 256 - h) continue;
    if (boxes.some(p => p.name === name || (Math.abs(p.left-left) < p.w+w+13 && Math.abs(p.top-top) < p.h+h+11))) continue;
    boxes.push({ left, top, w, h, name });
    ctx.save();
    ctx.translate(left, top);
    if (rank === 4) ctx.rotate(((angle + 270) % 180 - 90) * Math.PI / 180);
    ctx.font = (rank < 2 ? "600 13px" : "12px") + " Microsoft YaHei, sans-serif";
    ctx.strokeStyle = "#ffffffdf";
    ctx.lineWidth = 3;
    ctx.strokeText(name, 0, 0);
    ctx.fillStyle = ["#387fb1","#4b70aa","#64738b","#38865c","#838995"][rank];
    ctx.fillText(name, 0, 0);
    ctx.restore();
  }
}

export function mountBase(map, L) {
  map.attributionControl.setPrefix(false);
  const LocalLayer = L.GridLayer.extend({
    createTile(coords, done) {
      const canvas = document.createElement("canvas");
      const ratio = Math.min(2, window.devicePixelRatio || 1);
      canvas.width = canvas.height = Math.round(256 * ratio);
      const ctx = canvas.getContext("2d");
      ctx.scale(ratio, ratio);
      const area = region(coords);
      const empty = message => {
        ctx.fillStyle = "#e9eef5";
        ctx.fillRect(0, 0, 256, 256);
        ctx.fillStyle = "#798698";
        ctx.font = "12px sans-serif";
        ctx.textAlign = "center";
        ctx.fillText(message, 128, 128);
        done(null, canvas);
      };
      if (!area) queueMicrotask(() => empty("杭州离线底图范围外"));
      else load(area.level).then(data => {
        draw(ctx, data[area.key], area, coords.z);
        done(null, canvas);
      }).catch(() => empty("底图暂不可用"));
      return canvas;
    },
  });
  const layer = new LocalLayer({ attribution: credits, noWrap: true, keepBuffer: 1 }).addTo(map);
  return () => layer.remove();
}
