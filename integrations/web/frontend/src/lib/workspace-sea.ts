// Adapted from the website's frontend/src/lib/ascii-sea.ts: the same fixed
// character grid, night inks and wave equations, without 3D or buoy layers.
export const WAVE_FPS = 12;
const MAX_WIDTH = 1600, MAX_HEIGHT = 400, FIRST_ROW = 30;
const SCALE = 1 / 1.2, ATLAS_WIDTH = 12, ATLAS_HEIGHT = 20;
const CELL_WIDTH = ATLAS_WIDTH * SCALE, CELL_HEIGHT = ATLAS_HEIGHT * SCALE;
const PALETTE = ['#254368', '#2E527D', '#3A6494', '#4C7BAC'];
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

  function render(time: number) {
    for (let row = 0; row < rows; row++) {
      const a = -(row + FIRST_ROW) * SCALE * .52 + time * .70;
      const b = (row + FIRST_ROW) * SCALE * .76 - time * .42;
      rowSinA[row] = Math.sin(a); rowCosA[row] = Math.cos(a);
      rowSinB[row] = Math.sin(b); rowCosB[row] = Math.cos(b);
    }
    for (let column = 0; column < columns; column++) {
      const worldX = (((column + offset + .5) * CELL_WIDTH) / MAX_WIDTH - .5) * 18;
      const surface = 32 + Math.round(Math.sin(worldX * .78 + time * .48) * .72 + Math.sin(worldX * .31 - time * .33) * .42);
      for (let row = 0; row < rows; row++) {
        const r = row + FIRST_ROW, index = row * columns + column;
        const swell = sinA[column] * rowCosA[row] + cosA[column] * rowSinA[row]
          + (sinB[column] * rowCosB[row] + cosB[column] * rowSinB[row]) * .5;
        const density = clamp(ranks[index] + swell * .075), ramp = r === surface ? surfaceOrder : order;
        const glyph = ramp[Math.round(density * (ramp.length - 1))];
        const tone = Math.min(3, Math.floor(clamp((swell + 1.5) / 3) * 3.95));
        const key = r < surface ? 0 : 1 + ((surface * PALETTE.length + tone) * glyphs.length + glyph);
        // Most cells do not change between 12 Hz ticks. Only repaint changed ink.
        if (previous[index] === key) continue;
        previous[index] = key;
        const x = column * CELL_WIDTH, y = Math.round(row * CELL_HEIGHT);
        const height = Math.round((row + 1) * CELL_HEIGHT) - y;
        ctx.clearRect(x, y, CELL_WIDTH, height);
        if (!key) continue;
        const fade = clamp((y + height / 2) / Math.min(120, canvas.height / 2));
        ctx.globalAlpha = fade * .5 * clamp((r - surface) / Math.max(1, FIRST_ROW + rows - 1 - surface));
        ctx.fillStyle = PALETTE[tone]; ctx.fillRect(x, y, CELL_WIDTH, height);
        ctx.globalAlpha = fade;
        ctx.drawImage(atlas, glyph * ATLAS_WIDTH, tone * ATLAS_HEIGHT, ATLAS_WIDTH, ATLAS_HEIGHT, x, y, CELL_WIDTH, height);
      }
    }
    ctx.globalAlpha = 1;
  }
  return { resize, render, dispose() { canvas.width = canvas.height = atlas.width = atlas.height = 0; } };
}
