// Adapted from the website's frontend/src/lib/ascii-sea.ts: the same fixed
// character grid, night inks and wave equations, without 3D or buoy layers.
export const WAVE_FPS = 12;
const MAX_WIDTH = 1600, MAX_HEIGHT = 400, HEADROOM = 6, FIRST_ROW = 30 - HEADROOM;
const SCALE = 1 / 1.2, ATLAS_WIDTH = 12, ATLAS_HEIGHT = 20;
const CELL_WIDTH = ATLAS_WIDTH * SCALE, CELL_HEIGHT = ATLAS_HEIGHT * SCALE;
const PALETTE = ['#254368', '#2E527D', '#3A6494', '#4C7BAC', '#5596B8', '#88C8D6', '#FFFFFF'];
const SYNTAX = '{}[]()<>=+-*/\\:;.,!?&|%^_0123456789abcdefABCDEF';
const CODE = [
  'constagent={ready:true,id:0x2A};', 'if(input.ok){sos.pause();}else{run();}',
  'letnext=queue[i+1]??null;', 'async()=>({ok:true,value:42});',
  'for(i=0;i<64;i++){tick(i);}', 'try{check(a!==b&&n>=0);}catch(e){retry(e);}',
  'data=[0,1,2,4,8,16];', "path.split('/').filter(Boolean);", 'flags=(a|b)^0xff;bits>>=1;',
];
const hash = (x: number, y: number) => { const n = Math.sin(x * 127.1 + y * 311.7) * 43758.5453; return n - Math.floor(n); };
const clamp = (n: number) => Math.max(0, Math.min(1, n));

export function createWorkspaceSea(canvas: HTMLCanvasElement) {
  const context = canvas.getContext('2d');
  const atlas = document.createElement('canvas'), ink = atlas.getContext('2d');
  if (!context || !ink) return null;
  const ctx = context;
  const spraySeed = Math.floor(Math.random() * 1_000_000);
  const glyphs = [...new Set(SYNTAX + CODE.join(''))];
  const glyphIndices = new Map(glyphs.map((glyph, index) => [glyph, index]));
  atlas.width = glyphs.length * ATLAS_WIDTH; atlas.height = PALETTE.length * ATLAS_HEIGHT;
  ink.font = '20px "Andale Mono", "AndaleMono", "Courier New", monospace';
  const metrics = glyphs.map(glyph => ink.measureText(glyph));
  const ascent = Math.max(...metrics.map(m => m.actualBoundingBoxAscent));
  const descent = Math.max(0, ...metrics.map(m => m.actualBoundingBoxDescent));
  const left = Math.max(0, ...metrics.map(m => m.actualBoundingBoxLeft));
  const right = Math.max(...metrics.map(m => m.actualBoundingBoxRight));
  const advance = Math.max(...metrics.map(m => m.width), left + right);
  const scale = Math.min(1, ATLAS_WIDTH / advance, ATLAS_HEIGHT / (ascent + descent));
  const xOffset = (ATLAS_WIDTH - advance * scale) / 2 + left * scale;
  const baseline = (ATLAS_HEIGHT - (ascent + descent) * scale) / 2 + ascent * scale;
  for (let glyph = 0; glyph < glyphs.length; glyph++) for (let tone = 0; tone < PALETTE.length; tone++) {
    ink.save(); ink.translate(glyph * ATLAS_WIDTH + xOffset, tone * ATLAS_HEIGHT + baseline);
    ink.scale(scale, scale); ink.fillStyle = PALETTE[tone]; ink.fillText(glyphs[glyph], 0, 0); ink.restore();
  }
  // Measure ink once, not every frame or resize. No live font rasterization.
  const pixels = ink.getImageData(0, 0, atlas.width, ATLAS_HEIGHT).data;
  const coverage = new Float32Array(glyphs.length), densityRanks = new Float32Array(glyphs.length);
  for (let y = 0; y < ATLAS_HEIGHT; y++) for (let x = 0; x < atlas.width; x++) {
    coverage[Math.floor(x / ATLAS_WIDTH)] += pixels[(y * atlas.width + x) * 4 + 3];
  }
  const order = glyphs.map((_, i) => i).sort((a, b) => coverage[a] - coverage[b] || a - b);
  order.forEach((glyph, rank) => densityRanks[glyph] = rank / (order.length - 1));
  const surfaceOrder = order.filter(i => !'=_-'.includes(glyphs[i]));
  let width = 0, height = 0, columns = 0, rows = 0, offset = 0;
  let ranks = new Float32Array(0), previous = new Int32Array(0);
  let sinA = new Float32Array(0), cosA = new Float32Array(0), sinB = new Float32Array(0), cosB = new Float32Array(0);
  let rowSinA = new Float32Array(0), rowCosA = new Float32Array(0);
  let rowSinB = new Float32Array(0), rowCosB = new Float32Array(0);

  function resize(displayWidth: number, displayHeight: number) {
    // Decorative pixels stay at DPR 1 and never exceed 1600×400, even at 4K/Retina.
    const next = Math.max(1, Math.min(MAX_WIDTH, Math.ceil(displayWidth)));
    const nextHeight = Math.max(1, Math.min(MAX_HEIGHT, Math.ceil(displayHeight)));
    if (width === next && height === nextHeight) return false;
    width = next; height = nextHeight; canvas.width = width; canvas.height = height;
    columns = Math.ceil(width / CELL_WIDTH); offset = Math.floor((MAX_WIDTH - width) / CELL_WIDTH / 2);
    rows = Math.ceil(height / CELL_HEIGHT);
    rowSinA = new Float32Array(rows); rowCosA = new Float32Array(rows);
    rowSinB = new Float32Array(rows); rowCosB = new Float32Array(rows);
    ranks = new Float32Array(columns * rows); previous = new Int32Array(columns * rows).fill(-1);
    sinA = new Float32Array(columns); cosA = new Float32Array(columns);
    sinB = new Float32Array(columns); cosB = new Float32Array(columns);
    for (let column = 0; column < columns; column++) {
      const c = column + offset;
      sinA[column] = Math.sin(c * SCALE * .10); cosA[column] = Math.cos(c * SCALE * .10);
      sinB[column] = Math.sin(c * SCALE * .045); cosB[column] = Math.cos(c * SCALE * .045);
      for (let row = 0; row < rows; row++) {
        const r = row + FIRST_ROW, code = CODE[r % CODE.length], start = Math.floor(hash(0, r) * code.length);
        const glyph = hash(c, r) < .25 ? SYNTAX[Math.floor(hash(c + 67, r + 19) * SYNTAX.length)] : code[(c + start) % code.length];
        ranks[row * columns + column] = densityRanks[glyphIndices.get(glyph)!];
      }
    }
    return true;
  }

  function drawSpray(x: number, y: number, direction: number, age: number, strength: number, seed: number) {
    const text = CODE[Math.abs(seed) % CODE.length];
    for (let i = 0; i < 6; i++) {
      const t = age - i * .045;
      if (t <= 0 || t >= 1) continue;
      const px = Math.round(x + direction * (t * (32 + hash(seed, i) * 55) + (i % 3 - 1) * CELL_WIDTH));
      const py = Math.round(y - 4 * t * (1 - t) * (22 + hash(i, seed) * 26) + 64 * t * t);
      const glyph = glyphIndices.get(text[i])!;
      ctx.globalAlpha = strength * clamp(t * 7) * (1 - t * t);
      ctx.drawImage(atlas, glyph * ATLAS_WIDTH, 6 * ATLAS_HEIGHT, ATLAS_WIDTH, ATLAS_HEIGHT, px, py, CELL_WIDTH, CELL_HEIGHT);
      // Restore the sea under each drifting character on the next tick.
      for (let r = Math.floor(py / CELL_HEIGHT); r <= Math.floor(py / CELL_HEIGHT) + 1; r++) {
        for (let c = Math.floor(px / CELL_WIDTH); c <= Math.floor(px / CELL_WIDTH) + 1; c++) {
          if (c >= 0 && c < columns && r >= 0 && r < rows) previous[r * columns + c] = -1;
        }
      }
    }
  }

  function render(time: number, intensity = 0) {
    const activity = Math.round(intensity * 10);
    const depth = rows - HEADROOM;
    // Both wakes leave the same rounded tip just above the composer.
    const tip = HEADROOM + .25;
    const arm = (reach: number) => depth * (Math.hypot(reach, .065) - .065);
    const upperArm = (reach: number) => tip + arm(reach) * .56;
    for (let row = 0; row < rows; row++) {
      const a = -(row + FIRST_ROW) * SCALE * .52 + time * .70;
      const b = (row + FIRST_ROW) * SCALE * .76 - time * .42;
      rowSinA[row] = Math.sin(a); rowCosA[row] = Math.cos(a);
      rowSinB[row] = Math.sin(b); rowCosB[row] = Math.cos(b);
    }
    for (let column = 0; column < columns; column++) {
      const worldX = (((column + offset + .5) * CELL_WIDTH) / MAX_WIDTH - .5) * 18;
      const wave = Math.sin(worldX * .78 + time * .48) * .72 + Math.sin(worldX * .31 - time * .33) * .42;
      // The bow sits behind the composer. Crests travel out from its centre
      // and curve down the sides, leaving quieter water between them.
      const side = (column + .5) * CELL_WIDTH * 2 / width - 1;
      const reach = Math.abs(side);
      const phase = reach * 16 - time * 2.2 + side * .8;
      const surge = Math.sin(phase) + .4 * Math.sin(phase * 1.7 + side * 3);
      const strength = intensity * clamp((intensity - reach) * 4 + 1);
      // Lift the outer arms of the V in rolling peaks, not the whole horizon.
      const lift = strength * clamp((reach - .52) / .28) * clamp((Math.sin(phase) + .25) / 1.25) ** 2;
      const ripple = clamp(reach * 4);
      const bow = tip + arm(reach) * .98 + surge * .55 * ripple - lift * depth * .21;
      // The high swell breaks above the wake, with a darker trough between layers.
      const edge = strength * clamp((reach - .38) / .37);
      // A long rising face and a short steep lip travel out along each arm.
      const angle = phase - Math.PI / 2;
      const flank = Math.atan2(Math.sin(angle), Math.cos(angle));
      const breaker = clamp(1 - Math.abs(flank) / (flank < 0 ? 2.5 : 1.05));
      const ridge = upperArm(reach) + wave * .6 * ripple - edge * 6 * breaker;
      const surface = FIRST_ROW + Math.round(strength * ridge + (1 - strength) * (HEADROOM + 2 + wave));
      for (let row = 0; row < rows; row++) {
        const r = row + FIRST_ROW, index = row * columns + column;
        const swell = sinA[column] * rowCosA[row] + cosA[column] * rowSinA[row]
          + (sinB[column] * rowCosB[row] + cosB[column] * rowSinB[row]) * .5;
        const distance = (row - bow) / (.9 + reach);
        const crest = clamp(1 - Math.abs(distance));
        const splash = clamp(1 - Math.abs(distance + 1)) * clamp((surge - .55) * 2) * ranks[index];
        const high = clamp(1 - Math.abs(row - ridge) / 1.65);
        const foam = Math.max(strength * (crest * (.65 + .3 * surge + lift * .45) + splash),
          strength * high * (.68 + .18 * surge + edge * breaker));
        const flow = swell + strength * (surge * clamp(1 - Math.abs(distance) / 3) - .8 * clamp(distance))
          + edge * (high * breaker - .6);
        const density = clamp(ranks[index] + flow * .075 + foam * .36), ramp = r === surface ? surfaceOrder : order;
        const glyph = ramp[Math.round(density * (ramp.length - 1))];
        const tone = foam > .78 ? 5 : foam > .28 ? 4 : Math.floor(clamp((flow + 1.5) / 3) * 3.95);
        const key = r < surface ? 0 : 1 + (((surface * 11 + activity) * PALETTE.length + tone) * glyphs.length + glyph);
        // Most cells do not change between 12 Hz ticks. Only repaint changed ink.
        if (previous[index] === key) continue;
        previous[index] = key;
        const x = column * CELL_WIDTH, y = Math.round(row * CELL_HEIGHT);
        const height = Math.round((row + 1) * CELL_HEIGHT) - y;
        ctx.clearRect(x, y, CELL_WIDTH, height);
        if (!key) continue;
        const water = clamp((y + height / 2 - HEADROOM * CELL_HEIGHT) / Math.min(120, (canvas.height - HEADROOM * CELL_HEIGHT) / 2));
        const fade = clamp(water + activity * (tone >= 4 ? .09 : .04));
        ctx.globalAlpha = fade * .5 * clamp((r - surface) / Math.max(1, FIRST_ROW + rows - 1 - surface));
        ctx.fillStyle = PALETTE[Math.min(3, tone)]; ctx.fillRect(x, y, CELL_WIDTH, height);
        ctx.globalAlpha = fade;
        ctx.drawImage(atlas, glyph * ATLAS_WIDTH, tone * ATLAS_HEIGHT, ATLAS_WIDTH, ATLAS_HEIGHT, x, y, CELL_WIDTH, height);
      }
    }
    // Release fragments just before the lip passes, then fade them on the way down.
    if (intensity > .8) for (const direction of [-1, 1]) {
      const reach = .82;
      const peak = reach * (16 + direction * .8) - Math.PI / 2;
      const cycle = (time * 2.2 - peak + .32) / (2 * Math.PI);
      const crest = Math.floor(cycle);
      const age = (cycle - crest) / .59;
      if (age >= 1.225) continue;
      const x = width * (1 + reach * direction) / 2;
      // One independent draw per side, wake and crest, stable across frames.
      for (const wake of [0, 1]) {
        const lane = (direction > 0 ? 2 : 0) + wake;
        if (hash(spraySeed + crest, lane) >= .2) continue;
        const row = wake === 0 ? upperArm(reach) - 6 : tip + arm(reach) * .98 + .55 - depth * .21;
        drawSpray(x, row * CELL_HEIGHT, direction, age, (intensity - .8) * 5, spraySeed + crest * 4 + lane);
      }
    }
    ctx.globalAlpha = 1;
  }
  return { resize, render, dispose() { canvas.width = canvas.height = atlas.width = atlas.height = 0; } };
}
