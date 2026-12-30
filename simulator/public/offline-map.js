// San Francisco Road Network, Free-Ride Cruise Simulator, Optional Route Overlay,
// and High-Contrast Offline Canvas Vector Map Renderer (matching protocol-v1.md projection)

import { bearingBetween, distanceMeters, normalizeDeg, shortestAngleDelta } from "./protocol.js";

// ---- Real San Francisco Free-Ride Cruise Loop (Market St -> Embarcadero -> Broadway -> Van Ness -> Fell -> Market) ----
export const SF_CRUISE_LOOP = [
  { lat: 37.7751, lon: -122.4193, road: "Market St" },
  { lat: 37.7785, lon: -122.4148, road: "Market St" },
  { lat: 37.7824, lon: -122.4100, road: "Market St" },
  { lat: 37.7858, lon: -122.4058, road: "Market St" },
  { lat: 37.7894, lon: -122.4013, road: "Market St" },
  { lat: 37.7931, lon: -122.3967, road: "Market St" },
  { lat: 37.7955, lon: -122.3937, road: "The Embarcadero", turn: { icon: "left", text: "The Embarcadero" } },
  { lat: 37.7995, lon: -122.3983, road: "The Embarcadero" },
  { lat: 37.8035, lon: -122.4024, road: "The Embarcadero" },
  { lat: 37.8068, lon: -122.4071, road: "Bay St", turn: { icon: "left", text: "Bay St" } },
  { lat: 37.8055, lon: -122.4150, road: "Bay St" },
  { lat: 37.8036, lon: -122.4239, road: "Van Ness Ave", turn: { icon: "left", text: "Van Ness Ave" } },
  { lat: 37.7991, lon: -122.4230, road: "Van Ness Ave" },
  { lat: 37.7924, lon: -122.4216, road: "Van Ness Ave" },
  { lat: 37.7853, lon: -122.4202, road: "Van Ness Ave" },
  { lat: 37.7793, lon: -122.4190, road: "Van Ness Ave" },
  { lat: 37.7751, lon: -122.4193, road: "Market St", turn: { icon: "left", text: "Market St" } },
];

// ---- Offline Vector Geometry (Real SF Lat/Lon Coordinates) ----
const BAY_WATER_POLYGONS = [
  // San Francisco Bay east & north waterfront
  [
    [37.8250, -122.4450],
    [37.8100, -122.4450],
    [37.8076, -122.4230],
    [37.8092, -122.4105],
    [37.8065, -122.4028],
    [37.7998, -122.3964],
    [37.7958, -122.3918],
    [37.7890, -122.3872],
    [37.7810, -122.3860],
    [37.7700, -122.3855],
    [37.7550, -122.3820],
    [37.7550, -122.3500],
    [37.8250, -122.3500],
  ],
];

const PARK_POLYGONS = [
  // Golden Gate Park Panhandle & east end
  {
    name: "Panhandle",
    pts: [
      [37.7736, -122.4545],
      [37.7746, -122.4380],
      [37.7720, -122.4378],
      [37.7712, -122.4545],
    ],
  },
  // Alamo Square
  {
    name: "Alamo Sq",
    pts: [
      [37.7774, -122.4357],
      [37.7774, -122.4335],
      [37.7751, -122.4335],
      [37.7751, -122.4357],
    ],
  },
  // Civic Center Plaza
  {
    name: "Civic Center",
    pts: [
      [37.7804, -122.4184],
      [37.7804, -122.4158],
      [37.7782, -122.4158],
      [37.7782, -122.4184],
    ],
  },
  // Yerba Buena Gardens
  {
    name: "Yerba Buena",
    pts: [
      [37.7859, -122.4036],
      [37.7848, -122.4018],
      [37.7834, -122.4032],
      [37.7845, -122.4050],
    ],
  },
  // Lafayette Park
  {
    name: "Lafayette Park",
    pts: [
      [37.7924, -122.4293],
      [37.7924, -122.4264],
      [37.7905, -122.4264],
      [37.7905, -122.4293],
    ],
  },
  // Washington Square
  {
    name: "Washington Sq",
    pts: [
      [37.8012, -122.4109],
      [37.8012, -122.4092],
      [37.8001, -122.4092],
      [37.8001, -122.4109],
    ],
  },
  // Mission Dolores Park
  {
    name: "Dolores Park",
    pts: [
      [37.7607, -122.4282],
      [37.7607, -122.4258],
      [37.7582, -122.4258],
      [37.7582, -122.4282],
    ],
  },
  // Fort Mason
  {
    name: "Fort Mason",
    pts: [
      [37.8077, -122.4316],
      [37.8077, -122.4255],
      [37.8042, -122.4255],
      [37.8042, -122.4316],
    ],
  },
];

const SF_ARTERIALS = [
  // Primary arterials
  { name: "Market St", cls: "primary", pts: [[37.7625, -122.4352], [37.7751, -122.4193], [37.7858, -122.4058], [37.7955, -122.3937]] },
  { name: "The Embarcadero", cls: "primary", pts: [[37.7705, -122.3882], [37.7880, -122.3890], [37.7955, -122.3937], [37.8035, -122.4024], [37.8080, -122.4112]] },
  { name: "Van Ness Ave", cls: "primary", pts: [[37.7680, -122.4177], [37.7751, -122.4193], [37.7853, -122.4202], [37.7991, -122.4230], [37.8065, -122.4246]] },
  { name: "Mission St", cls: "secondary", pts: [[37.7600, -122.4195], [37.7740, -122.4172], [37.7845, -122.4040], [37.7938, -122.3926]] },
  { name: "Howard St", cls: "secondary", pts: [[37.7720, -122.4150], [37.7832, -122.4020], [37.7918, -122.3912]] },
  { name: "Folsom St", cls: "secondary", pts: [[37.7680, -122.4155], [37.7818, -122.4002], [37.7902, -122.3898]] },
  { name: "Harrison St", cls: "secondary", pts: [[37.7660, -122.4130], [37.7802, -122.3985], [37.7886, -122.3885]] },
  { name: "Geary Blvd", cls: "primary", pts: [[37.7830, -122.4480], [37.7853, -122.4202], [37.7875, -122.4040]] },
  { name: "California St", cls: "secondary", pts: [[37.7876, -122.4460], [37.7905, -122.4214], [37.7934, -122.3965]] },
  { name: "Broadway", cls: "secondary", pts: [[37.7944, -122.4380], [37.7966, -122.4225], [37.7985, -122.4045], [37.7995, -122.3983]] },
  { name: "Lombard St", cls: "primary", pts: [[37.7997, -122.4440], [37.8017, -122.4236], [37.8037, -122.4045]] },
  { name: "Bay St", cls: "secondary", pts: [[37.8020, -122.4420], [37.8036, -122.4239], [37.8068, -122.4071]] },
  { name: "Columbus Ave", cls: "secondary", pts: [[37.7955, -122.4028], [37.7990, -122.4072], [37.8036, -122.4135], [37.8066, -122.4176]] },
  { name: "Fell St", cls: "secondary", pts: [[37.7730, -122.4480], [37.7755, -122.4260], [37.7768, -122.4195]] },
  { name: "Oak St", cls: "secondary", pts: [[37.7718, -122.4480], [37.7743, -122.4260], [37.7756, -122.4193]] },
  { name: "Polk St", cls: "minor", pts: [[37.7765, -122.4179], [37.7900, -122.4204], [37.8058, -122.4234]] },
  { name: "Larkin St", cls: "minor", pts: [[37.7775, -122.4163], [37.7910, -122.4188], [37.8055, -122.4216]] },
  { name: "Hyde St", cls: "minor", pts: [[37.7790, -122.4148], [37.7920, -122.4172], [37.8062, -122.4200]] },
  { name: "Taylor St", cls: "minor", pts: [[37.7824, -122.4102], [37.7955, -122.4128], [37.8074, -122.4152]] },
  { name: "Powell St", cls: "minor", pts: [[37.7845, -122.4076], [37.7975, -122.4102], [37.8075, -122.4122]] },
  { name: "Kearny St", cls: "minor", pts: [[37.7878, -122.4036], [37.8005, -122.4059], [37.8065, -122.4071]] },
  { name: "Montgomery St", cls: "minor", pts: [[37.7892, -122.4015], [37.8015, -122.4038]] },
  { name: "Battery St", cls: "minor", pts: [[37.7910, -122.3994], [37.8025, -122.4016]] },
  { name: "4th St", cls: "minor", pts: [[37.7755, -122.3945], [37.7858, -122.4058]] },
  { name: "3rd St", cls: "minor", pts: [[37.7768, -122.3924], [37.7872, -122.4036]] },
  { name: "6th St", cls: "minor", pts: [[37.7722, -122.3982], [37.7824, -122.4095]] },
  { name: "8th St", cls: "minor", pts: [[37.7700, -122.4045], [37.7785, -122.4148]] },
  { name: "Divisadero St", cls: "secondary", pts: [[37.7640, -122.4368], [37.7850, -122.4398], [37.8035, -122.4430]] },
  { name: "Gough St", cls: "minor", pts: [[37.7725, -122.4216], [37.7920, -122.4252], [37.8035, -122.4274]] },
  { name: "Sutter St", cls: "minor", pts: [[37.7855, -122.4350], [37.7880, -122.4160], [37.7905, -122.3988]] },
  { name: "Post St", cls: "minor", pts: [[37.7844, -122.4350], [37.7868, -122.4160], [37.7892, -122.4005]] },
  { name: "Bush St", cls: "minor", pts: [[37.7868, -122.4350], [37.7893, -122.4160], [37.7916, -122.3976]] },
  { name: "Pine St", cls: "minor", pts: [[37.7880, -122.4350], [37.7904, -122.4160], [37.7928, -122.3964]] },
  { name: "Sacramento St", cls: "minor", pts: [[37.7896, -122.4350], [37.7923, -122.4160], [37.7948, -122.3948]] },
  { name: "Washington St", cls: "minor", pts: [[37.7916, -122.4350], [37.7943, -122.4160], [37.7966, -122.3958]] },
  { name: "Pacific Ave", cls: "minor", pts: [[37.7932, -122.4350], [37.7958, -122.4160], [37.7982, -122.3970]] },
  { name: "Union St", cls: "minor", pts: [[37.7968, -122.4380], [37.7995, -122.4180], [37.8016, -122.4015]] },
  { name: "Chestnut St", cls: "minor", pts: [[37.7999, -122.4420], [37.8027, -122.4235], [37.8048, -122.4058]] },
];

/**
 * Find the closest named road to (lat, lon) for free-ride HUD display.
 */
export function lookupNearestRoad(lat, lon) {
  let bestRoad = "San Francisco Rd";
  let bestDist = Infinity;

  for (const road of SF_ARTERIALS) {
    for (let i = 0; i < road.pts.length - 1; i++) {
      const [aLat, aLon] = road.pts[i];
      const [bLat, bLon] = road.pts[i + 1];
      const d = pointToSegmentMeters(lat, lon, aLat, aLon, bLat, bLon);
      if (d < bestDist) {
        bestDist = d;
        bestRoad = road.name;
      }
    }
  }
  return bestDist < 250 ? bestRoad : "Bay Area Ride";
}

function pointToSegmentMeters(pLat, pLon, aLat, aLon, bLat, bLon) {
  const cosLat = Math.cos((pLat * Math.PI) / 180);
  const px = (pLon - aLon) * 111320 * cosLat;
  const py = (pLat - aLat) * 111320;
  const bx = (bLon - aLon) * 111320 * cosLat;
  const by = (bLat - aLat) * 111320;
  const lenSq = bx * bx + by * by;
  if (lenSq < 1e-6) return Math.hypot(px, py);
  const t = Math.max(0, Math.min(1, (px * bx + py * by) / lenSq));
  return Math.hypot(px - t * bx, py - t * by);
}

/**
 * Stateful Free-Ride Cruise Simulator along real SF streets (and supports arbitrary
 * user map click teleport/cruise direction!).
 */
export class CruiseSimulator {
  constructor() {
    this.waypoints = SF_CRUISE_LOOP;
    this.segIndex = 1; // Starts near Civic Center / Market St heading NE
    this.segProgress = 0.25;
    this.customHeading = null;
    this.targetPoint = null;
    this.lat = 37.7795;
    this.lon = -122.4136;
    this.hdg = 45.0;
    this.baseSpeedKmh = 28.0;
    this.speedKmh = 28.0;
    this.road = "Market St";
    this.playing = true;
    this.syncFromLoop();
  }

  syncFromLoop() {
    const a = this.waypoints[this.segIndex];
    const b = this.waypoints[(this.segIndex + 1) % this.waypoints.length];
    this.lat = a.lat + (b.lat - a.lat) * this.segProgress;
    this.lon = a.lon + (b.lon - a.lon) * this.segProgress;
    this.hdg = bearingBetween(a.lat, a.lon, b.lat, b.lon);
    this.road = a.road;
  }

  teleport(lat, lon) {
    // Check if near the cruise loop; if close, snap smoothly onto the loop; else free-cruise from here!
    let bestSeg = -1;
    let bestT = 0;
    let bestDist = Infinity;
    for (let i = 0; i < this.waypoints.length - 1; i++) {
      const a = this.waypoints[i];
      const b = this.waypoints[i + 1];
      const cosLat = Math.cos((lat * Math.PI) / 180);
      const px = (lon - a.lon) * 111320 * cosLat;
      const py = (lat - a.lat) * 111320;
      const bx = (b.lon - a.lon) * 111320 * cosLat;
      const by = (b.lat - a.lat) * 111320;
      const lenSq = bx * bx + by * by;
      const t = lenSq > 0 ? Math.max(0, Math.min(1, (px * bx + py * by) / lenSq)) : 0;
      const dist = Math.hypot(px - t * bx, py - t * by);
      if (dist < bestDist) {
        bestDist = dist;
        bestSeg = i;
        bestT = t;
      }
    }

    if (bestDist < 120 && bestSeg >= 0) {
      this.customHeading = null;
      this.segIndex = bestSeg;
      this.segProgress = bestT;
      this.lat = lat;
      this.lon = lon;
      const a = this.waypoints[bestSeg];
      const b = this.waypoints[bestSeg + 1];
      this.hdg = bearingBetween(a.lat, a.lon, b.lat, b.lon);
      this.road = a.road;
    } else {
      // Free-cruise smoothly in the direction from previous rider position to clicked point
      const dir = distanceMeters(this.lat, this.lon, lat, lon) > 15
        ? bearingBetween(this.lat, this.lon, lat, lon)
        : this.hdg;
      this.lat = lat;
      this.lon = lon;
      this.hdg = dir;
      this.customHeading = dir;
      this.road = lookupNearestRoad(lat, lon);
    }
  }

  step(dtSec) {
    if (!this.playing) {
      this.speedKmh = Math.max(0, this.speedKmh * 0.7);
      return this.getState();
    }

    const jitter = Math.sin(Date.now() * 0.0011) * 2.4;
    this.speedKmh = Math.max(4, this.baseSpeedKmh + jitter);
    const stepMeters = (this.speedKmh / 3.6) * dtSec;

    if (this.customHeading !== null) {
      // Free-roam cruise anywhere on earth (gentle scenic curve)
      this.customHeading = normalizeDeg(this.customHeading + Math.sin(Date.now() * 0.0003) * 4 * dtSec);
      this.hdg = this.customHeading;
      const rad = (this.hdg * Math.PI) / 180;
      const dNorth = stepMeters * Math.cos(rad);
      const dEast = stepMeters * Math.sin(rad);
      this.lat += dNorth / 111320.0;
      this.lon += dEast / (111320.0 * Math.cos((this.lat * Math.PI) / 180));
      this.road = lookupNearestRoad(this.lat, this.lon);
      return this.getState();
    }

    let remaining = stepMeters;
    let guard = 0;
    while (remaining > 0 && guard++ < 8) {
      const a = this.waypoints[this.segIndex];
      const b = this.waypoints[(this.segIndex + 1) % (this.waypoints.length - 1)];
      const segLen = Math.max(1, distanceMeters(a.lat, a.lon, b.lat, b.lon));
      const leftOnSeg = (1 - this.segProgress) * segLen;

      if (remaining < leftOnSeg) {
        this.segProgress += remaining / segLen;
        remaining = 0;
      } else {
        remaining -= leftOnSeg;
        this.segIndex = (this.segIndex + 1) % (this.waypoints.length - 1);
        this.segProgress = 0;
      }
    }

    const a = this.waypoints[this.segIndex];
    const b = this.waypoints[(this.segIndex + 1) % (this.waypoints.length - 1)];
    this.lat = a.lat + (b.lat - a.lat) * this.segProgress;
    this.lon = a.lon + (b.lon - a.lon) * this.segProgress;
    const targetHdg = bearingBetween(a.lat, a.lon, b.lat, b.lon);
    // Smooth steering turn transition
    const delta = shortestAngleDelta(targetHdg, this.hdg);
    this.hdg = normalizeDeg(this.hdg + delta * Math.min(1, dtSec * 3.5));
    this.road = a.road;

    return this.getState();
  }

  getRouteGeoJson() {
    return {
      type: "Feature",
      properties: { name: "SF Waterfront Ride" },
      geometry: {
        type: "LineString",
        coordinates: this.waypoints.map((w) => [w.lon, w.lat]),
      },
    };
  }

  /**
   * Compute upcoming turn instruction when Optional Route Overlay is ON.
   */
  getUpcomingTurn() {
    if (this.customHeading !== null) {
      return { icon: "straight", dist: 240, text: this.road };
    }
    const maxSegs = this.waypoints.length - 1;
    let dist = 0;
    const curA = this.waypoints[this.segIndex];
    const curB = this.waypoints[(this.segIndex + 1) % maxSegs];
    dist += (1 - this.segProgress) * distanceMeters(curA.lat, curA.lon, curB.lat, curB.lon);

    for (let offset = 1; offset <= maxSegs; offset++) {
      const idx = (this.segIndex + offset) % maxSegs;
      const wp = this.waypoints[idx];
      if (wp.turn) {
        return {
          icon: wp.turn.icon,
          dist: Math.max(10, Math.round(dist / 10) * 10),
          text: wp.turn.text,
        };
      }
      const next = this.waypoints[(idx + 1) % maxSegs];
      dist += distanceMeters(wp.lat, wp.lon, next.lat, next.lon);
    }
    return { icon: "straight", dist: 150, text: this.road };
  }

  getState() {
    return {
      lat: this.lat,
      lon: this.lon,
      hdg: this.hdg,
      spd: Number(this.speedKmh.toFixed(1)),
      road: this.road,
    };
  }
}

// ---- High-Contrast Offline Vector Map Renderer (MAXAPACITY V4 Race-Team x Tron Neo-Chrome) ----
const PALETTES = {
  dark: {
    bg: "#131316",
    block: "#1b1b1e",
    water: "#0c1d2a",
    waterEdge: "#1fe0fa",
    park: "#152522",
    parkEdge: "#21403a",
    grid: "#22232a",
    minor: "#2d2e36",
    secondary: "#424552",
    primaryCasing: "#0b0b14",
    primary: "#8a94a3",
    routeGlow: "rgba(31, 224, 250, 0.34)",
    route: "#1fe0fa",
    label: "#f8f6f2",
    labelStroke: "#0b0b14",
    waterLabel: "#1fe0fa",
  },
  light: {
    bg: "#f2f3f5",
    block: "#e4e7ec",
    water: "#bae6fd",
    waterEdge: "#1fe0fa",
    park: "#d1fae5",
    parkEdge: "#6ee7b7",
    grid: "#dde1e7",
    minor: "#ffffff",
    secondary: "#ffffff",
    primaryCasing: "#303036",
    primary: "#ffea19",
    routeGlow: "rgba(31, 224, 250, 0.35)",
    route: "#0891b2",
    label: "#131316",
    labelStroke: "#ffffff",
    waterLabel: "#0369a1",
  },
};

/**
 * Render a crisp, geo-exact vector map onto any HTMLCanvasElement.
 * Uses the exact same tangent-plane + bearing rotation as protocol-v1.md!
 */
export function renderOfflineVectorMap(
  canvas,
  {
    lat0,
    lon0,
    mpp,
    bearing = 0,
    dark = true,
    routeWaypoints = null,
    showRider = false,
    rider = null,
    dpr = 1,
  }
) {
  const ctx = canvas.getContext("2d", { willReadFrequently: true });
  const w = canvas.width / dpr;
  const h = canvas.height / dpr;
  const theme = dark ? PALETTES.dark : PALETTES.light;

  ctx.save();
  ctx.scale(dpr, dpr);

  // Base land background
  ctx.fillStyle = theme.bg;
  ctx.fillRect(0, 0, w, h);

  const cosLat = Math.cos((lat0 * Math.PI) / 180);
  const theta = (bearing * Math.PI) / 180;
  const cosT = Math.cos(theta);
  const sinT = Math.sin(theta);

  const project = (lat, lon) => {
    const dyN = (lat - lat0) * 111320.0;
    const dxE = (lon - lon0) * 111320.0 * cosLat;
    const xMap = dxE * cosT - dyN * sinT;
    const yMap = -(dxE * sinT + dyN * cosT);
    return [w / 2 + xMap / mpp, h / 2 + yMap / mpp];
  };

  // Subtle city street block grid (world-locked 110m blocks so ANY location on Earth has rich road context)
  const stepDegLat = 0.0011; // ~122m
  const stepDegLon = 0.0014; // ~123m at SF lat
  const spanMeters = Math.hypot(w, h) * mpp * 0.65;
  const dLat = spanMeters / 111320.0;
  const dLon = spanMeters / (111320.0 * Math.max(0.1, cosLat));

  const startLat = Math.floor((lat0 - dLat) / stepDegLat) * stepDegLat;
  const endLat = lat0 + dLat;
  const startLon = Math.floor((lon0 - dLon) / stepDegLon) * stepDegLon;
  const endLon = lon0 + dLon;

  const gridLineWidth = Math.max(1, Math.min(4.5, 4.0 / mpp));
  ctx.strokeStyle = theme.grid;
  ctx.lineWidth = gridLineWidth;
  ctx.beginPath();
  let lineCount = 0;
  for (let la = startLat; la <= endLat && lineCount < 90; la += stepDegLat, lineCount++) {
    const [x1, y1] = project(la, startLon);
    const [x2, y2] = project(la, endLon);
    ctx.moveTo(x1, y1);
    ctx.lineTo(x2, y2);
  }
  lineCount = 0;
  for (let lo = startLon; lo <= endLon && lineCount < 90; lo += stepDegLon, lineCount++) {
    const [x1, y1] = project(startLat, lo);
    const [x2, y2] = project(endLat, lo);
    ctx.moveTo(x1, y1);
    ctx.lineTo(x2, y2);
  }
  ctx.stroke();

  // Bay Water polygons
  for (const poly of BAY_WATER_POLYGONS) {
    ctx.beginPath();
    poly.forEach(([la, lo], i) => {
      const [x, y] = project(la, lo);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    ctx.closePath();
    ctx.fillStyle = theme.water;
    ctx.fill();
    ctx.strokeStyle = theme.waterEdge;
    ctx.lineWidth = 2;
    ctx.stroke();
  }

  // Park polygons
  for (const park of PARK_POLYGONS) {
    ctx.beginPath();
    park.pts.forEach(([la, lo], i) => {
      const [x, y] = project(la, lo);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    ctx.closePath();
    ctx.fillStyle = theme.park;
    ctx.fill();
    ctx.strokeStyle = theme.parkEdge;
    ctx.lineWidth = 1.2;
    ctx.stroke();
  }

  // Roads (minor -> secondary -> primary)
  const scaleRoad = Math.max(0.55, Math.min(2.2, 1.35 / mpp));
  ctx.lineCap = "round";
  ctx.lineJoin = "round";

  const drawRoads = (cls, color, width, casingColor = null) => {
    for (const r of SF_ARTERIALS) {
      if (r.cls !== cls) continue;
      ctx.beginPath();
      r.pts.forEach(([la, lo], i) => {
        const [x, y] = project(la, lo);
        if (i === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      });
      if (casingColor) {
        ctx.strokeStyle = casingColor;
        ctx.lineWidth = width + 2.5;
        ctx.stroke();
      }
      ctx.strokeStyle = color;
      ctx.lineWidth = width;
      ctx.stroke();
    }
  };

  drawRoads("minor", theme.minor, Math.max(1.8, 3.2 * scaleRoad));
  drawRoads("secondary", theme.secondary, Math.max(2.8, 5.2 * scaleRoad));
  drawRoads("primary", theme.primary, Math.max(4.0, 7.2 * scaleRoad), theme.primaryCasing);

  // Optional Route Overlay
  if (routeWaypoints && routeWaypoints.length > 1) {
    ctx.beginPath();
    routeWaypoints.forEach((wp, i) => {
      const [x, y] = project(wp.lat, wp.lon);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    ctx.strokeStyle = theme.routeGlow;
    ctx.lineWidth = Math.max(8, 11 * scaleRoad);
    ctx.stroke();
    ctx.strokeStyle = theme.route;
    ctx.lineWidth = Math.max(3.5, 4.8 * scaleRoad);
    ctx.stroke();
  }

  // Street Labels (kept upright regardless of map bearing!)
  ctx.font = `600 ${w <= 240 ? 9 : 11}px -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif`;
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  ctx.lineWidth = 3;
  ctx.strokeStyle = theme.labelStroke;
  ctx.fillStyle = theme.label;

  for (const r of SF_ARTERIALS) {
    if (w <= 240 && r.cls === "minor") continue;
    const mid = Math.floor(r.pts.length / 2);
    const a = r.pts[Math.max(0, mid - 1)];
    const b = r.pts[mid];
    const [x, y] = project((a[0] + b[0]) * 0.5, (a[1] + b[1]) * 0.5);
    if (x > 16 && x < w - 16 && y > 36 && y < h - 36) {
      ctx.strokeText(r.name, x, y);
      ctx.fillText(r.name, x, y);
    }
  }

  // SF Bay water label
  const [bx, by] = project(37.798, -122.382);
  if (bx > 20 && bx < w - 20 && by > 20 && by < h - 20) {
    ctx.font = `600 ${w <= 240 ? 9 : 12}px -apple-system, BlinkMacSystemFont, sans-serif`;
    ctx.fillStyle = theme.waterLabel;
    ctx.fillText("SAN FRANCISCO BAY", bx, by);
  }

  // Optional rider marker (used on Phone Cockpit fallback, NOT baked into Band snapshot!)
  if (showRider && rider) {
    const [rx, ry] = project(rider.lat, rider.lon);
    const arrowDeg = normalizeDeg(rider.hdg - bearing);
    ctx.save();
    ctx.translate(rx, ry);
    ctx.rotate((arrowDeg * Math.PI) / 180);

    // Tron Cyan forward heading ray
    const rayGrad = ctx.createLinearGradient(0, -14, 0, -96);
    rayGrad.addColorStop(0, "rgba(31, 224, 250, 0.65)");
    rayGrad.addColorStop(1, "rgba(31, 224, 250, 0.0)");
    ctx.beginPath();
    ctx.moveTo(0, -14);
    ctx.lineTo(0, -96);
    ctx.strokeStyle = rayGrad;
    ctx.lineWidth = 2.2;
    ctx.setLineDash([5, 5]);
    ctx.stroke();
    ctx.setLineDash([]);

    // Accuracy halo in Tron Cyan
    ctx.beginPath();
    ctx.arc(0, 0, 19, 0, Math.PI * 2);
    ctx.fillStyle = "rgba(31, 224, 250, 0.18)";
    ctx.fill();
    ctx.strokeStyle = "rgba(31, 224, 250, 0.65)";
    ctx.lineWidth = 1.4;
    ctx.stroke();

    // Tron Cyan tail accent ("yellow leads, cyan trails")
    ctx.beginPath();
    ctx.moveTo(0, 7.5);
    ctx.lineTo(6.5, 11.5);
    ctx.lineTo(5, 14);
    ctx.lineTo(0, 10.6);
    ctx.lineTo(-5, 14);
    ctx.lineTo(-6.5, 11.5);
    ctx.closePath();
    ctx.fillStyle = "#1fe0fa";
    ctx.fill();
    ctx.strokeStyle = "#0b0b14";
    ctx.lineWidth = 1.4;
    ctx.stroke();

    // Voltage Yellow high-contrast rider chevron
    ctx.beginPath();
    ctx.moveTo(0, -13);
    ctx.lineTo(9.5, 9.5);
    ctx.lineTo(0, 4.8);
    ctx.lineTo(-9.5, 9.5);
    ctx.closePath();
    ctx.fillStyle = "#ffea19";
    ctx.fill();
    ctx.strokeStyle = "#0b0b14";
    ctx.lineWidth = 2.2;
    ctx.stroke();
    ctx.restore();
  }

  ctx.restore();
}
