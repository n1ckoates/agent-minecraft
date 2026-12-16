// Run from web/ with node scripts/blueprint.mjs to update public/cottage.svg.
// Pass --tsv to print the same block list for agent-minecraft preview world.
import { writeFileSync } from 'node:fs';
import assert from 'node:assert/strict';

const width = 12, depth = 9;
const blocks = new Map();

function put(x, y, z, state) {
  assert([x, y, z].every(Number.isInteger) && x >= 0 && x < width && z >= 0 && z < depth && y >= 0);
  const key = [x, y, z].join(',');
  assert(!blocks.has(key), 'Overlapping blocks at ' + key);
  blocks.set(key, { x, y, z, state });
}

// The front faces south (+Z). Leave a three-block garden before the door.
for (let x = 0; x < width; x++) {
  for (let z = 0; z < depth; z++) {
    const floor = x >= 2 && x <= 8 && z >= 1 && z <= 5;
    put(x, 0, z, floor ? 'oak_planks' : x === 5 && z > 5 ? 'stone_bricks' : 'grass_block');
  }
}

for (let y = 1; y <= 4; y++) {
  for (let z = 1; z <= 5; z++) {
    for (let x = 2; x <= 8; x++) {
      const end = z === 1 || z === 5;
      const side = x === 2 || x === 8;
      if (y > 1 && !end && !side) continue;
      let state = 'oak_planks';
      if (end && side) state = 'spruce_log';
      else if (x === 5 && z === 5 && (y === 2 || y === 3)) state = 'oak_door[facing=north,half=' + (y === 2 ? 'lower' : 'upper') + ']';
      else if ((y === 2 || y === 3) && (end ? x === 3 || x === 7 : z === 2 || z === 4)) state = 'glass';
      put(x, y, z, state);
    }
  }
}

// Half-block eaves project one block past the gable. Each slab connects
// to the roof behind it, leaving the exposed ends of the rafters visible.
for (let z = 1; z <= 6; z++) {
  for (let x = 1; x <= 9; x++) {
    if (x === 7 && z === 2) continue;
    const span = Math.abs(x - 5);
    const top = 8 - span;
    if (span === 4) {
      put(x, 4, z, 'spruce_slab[type=top]');
      continue;
    }
    put(x, top, z, 'spruce_slab[type=bottom]');
    if (z === 6) continue;
    for (let y = 5; y < top; y++) {
      if (y === top - 1) put(x, y, z, 'spruce_planks');
      else if (z === 1 || z === 5) put(x, y, z, x === 5 && y === 5 ? 'glass' : 'oak_planks');
    }
  }
}
for (let y = 2; y <= 8; y++) put(7, y, 2, 'bricks');
for (const x of [4, 5, 6]) put(x, 1, 6, 'oak_stairs[facing=north]');
for (const x of [3, 7]) put(x, 1, 6, 'spruce_trapdoor[half=top,facing=north]');

function spruce(x, z, height) {
  for (let y = 1; y <= height; y++) {
    const radius = y >= 2 && y <= 4 ? 1 : 0;
    for (let dx = -radius; dx <= radius; dx++) {
      for (let dz = -radius; dz <= radius; dz++) {
        if (y === 4 && (dx < 0 || dz < 0)) continue;
        if (y >= 3 && dx && dz) continue;
        const trunk = dx === 0 && dz === 0 && y < height;
        put(x + dx, y, z + dz, trunk ? 'spruce_log' : 'spruce_leaves[persistent=true]');
      }
    }
  }
}
spruce(10, 2, 5);
for (const [x, z] of [[0, 6], [1, 7], [8, 6], [10, 5]]) put(x, 1, z, 'oak_leaves[persistent=true]');
for (const [x, z] of [[0, 7], [3, 8], [4, 7], [2, 7], [10, 8], [11, 7], [10, 6], [11, 4], [1, 5], [3, 7], [6, 8]]) {
  put(x, 1, z, 'short_grass');
}
for (const start of [0, 7]) {
  for (let x = start; x < start + 3; x++) {
    put(x, 1, 8, `oak_fence[east=${x < start + 2},west=${x > start}]`);
  }
}

// Orthographic projection. One block is 32.5 units, with a 3:4 view
// direction in the horizontal plane and a 5:12 slope above it.
const point = (x, y, z) => [241 + 26 * x - 19.5 * z, 248 + 10 * x - 30 * y + 13 * z];
const ink = '#2347a0', paper = '#faf9f2';
const shade = 'url(#hatch)', dark = 'url(#shadow)', dots = 'url(#dots)';
const drawing = [`<svg role="img" aria-label="Cottage and a spruce tree on a ${width} by ${depth} block grid."
     xmlns="http://www.w3.org/2000/svg" viewBox="0 0 620 516" width="620" height="516"
     fill="none" stroke="${ink}" stroke-width="1.65" stroke-linejoin="round" stroke-linecap="round">
  <defs>
    <pattern id="hatch" width="3.2" height="3.2" patternUnits="userSpaceOnUse">
      <rect width="3.2" height="3.2" fill="${paper}" stroke="none"/>
      <path d="M0 3.2 3.2 0M-1 1 1 -1M2.2 4.2 4.2 2.2" stroke-width=".8"/>
    </pattern>
    <pattern id="shadow" width="3.2" height="3.2" patternUnits="userSpaceOnUse">
      <rect width="3.2" height="3.2" fill="${paper}" stroke="none"/>
      <path d="M0 0 3.2 3.2M-1 2.2 1 4.2M2.2 -1 4.2 1" stroke-width="1.12"/>
    </pattern>
    <pattern id="dots" width="3.9" height="3.9" patternUnits="userSpaceOnUse">
      <rect width="3.9" height="3.9" fill="${paper}" stroke="none"/>
      <circle cx="1.95" cy="1.95" r=".49" fill="${ink}" stroke="none"/>
    </pattern>`];

// Reusable face drawings. Geometry is in sixteenths of a block.
// Each stamp is anchored at the top corner nearest the viewer. Derive
// its SVG matrix from the same projection as the block positions.
function matrix(origin, across, down) {
  const delta = (a, b, scale = 1) => a.map((value, i) => (value - b[i]) / scale);
  return [
    ...delta(across, origin, 16),
    ...delta(down, origin, 16),
    ...delta(origin, point(1, 1, 1)),
  ].join(' ');
}
const faces = {
  top: matrix(point(0, 1, 0), point(1, 1, 0), point(0, 1, 1)),
  front: matrix(point(0, 1, 1), point(1, 1, 1), point(0, 0, 1)),
  side: matrix(point(1, 1, 1), point(1, 1, 0), point(1, 0, 1)),
};
const stamps = new Map();
function face(direction, fill, detail = '', weight = 1) {
  const shape = `<rect width="16" height="16" fill="${fill}" stroke-width="${weight}"/>${detail}`;
  const key = direction + shape;
  if (!stamps.has(key)) {
    const id = 'face' + stamps.size;
    stamps.set(key, id);
    drawing.push(`    <g id="${id}" transform="matrix(${faces[direction]})">${shape}</g>`);
  }
  return stamps.get(key);
}
const plank = '<path d="M0 0H16M0 8H16M0 16H16" stroke-width=".78"/>';
const atticWindow = face('front', ink, `<path fill="${paper}" d="M1 1h14v14H1z"/><path d="M8 1v14M1 8h14"/>`);
const glass = `<path fill="${paper}" d="M1 1h14v14H1z"/><path d="M8 1v14" stroke-width="1.5"/><path d="M3 6l2-3M10 9l3-5" stroke-width=".6"/>`;
const materials = {
  grass_block: [paper, dots, shade],
  stone_bricks: [dots, paper, shade],
  oak_planks: [paper, paper, dots, plank],
  spruce_planks: [dots, shade, shade],
  spruce_log: [paper, shade, shade],
  spruce_leaves: [paper, dots, dark],
  oak_leaves: [dots, dots, shade],
  glass: [paper, ink, ink, glass],
  bricks: [paper, dots, shade, '<path d="M0 8H16M5 0v8m6 0v8" stroke-width=".7"/>'],
};
const tiles = {};
for (const [name, [top, front, side, detail]] of Object.entries(materials)) {
  tiles[name] = {
    top: face('top', top, '', name === 'grass_block' ? .28 : 1),
    front: face('front', front, detail, name === 'oak_planks' ? .25 : 1),
    side: face('side', side, detail, name === 'spruce_planks' ? .4 : 1),
  };
}
const chimney = face('top', paper, `<path d="M3 3H13V13H3Z" fill="${ink}"/>`);
const doorTop = face('front', shade, `<path fill="${paper}" d="M2 2h12v12H2z"/><path d="M8 2v12M2 8h12"/>`);
const doorBase = face('front', shade, `<path fill="${paper}" d="M2 1h12v13H2z"/><path d="M6 1v13M10 1v13" stroke-width=".65"/><path fill="${ink}" d="M11 2h2v2h-2z"/>`);

// Project partial blocks on the same 16-pixel grid as the full faces.
function plate(id, top, thickness, length = 16, color = dots) {
  const origin = point(0, 0, 0);
  const shift = (y, z) => point(0, y, z).map((n, i) => n - origin[i]);
  drawing.push(`    <g id="${id}">`,
    `      <g transform="translate(${shift(top / 16 - 1, 0)})"><rect transform="matrix(${faces.top})" width="16" height="${length}" fill="${color}" stroke-width="1.15"/></g>`,
    `      <rect transform="matrix(${faces.side})" x="${16 - length}" y="${16 - top}" width="${length}" height="${thickness}" fill="${shade}" stroke-width=".6"/>`,
    `      <g transform="translate(${shift(0, length / 16 - 1)})"><rect transform="matrix(${faces.front})" y="${16 - top}" width="16" height="${thickness}" fill="${paper}" stroke-width="1"/></g>`,
    '    </g>');
}
plate('eave', 16, 8);
plate('course', 8, 8);
plate('sill', 16, 3, 16, paper);
plate('tread', 8, 8, 16, paper);
plate('riser', 16, 8, 8, paper);

// Section through the top of the terrain, keeping full blocks in the build.
const cut = 7 / 16;
for (const [side, fill] of [['front', dots], ['side', shade]]) {
  drawing.push(`    <rect id="ground-${side}" transform="matrix(${faces[side]})" width="16" height="${16 * (1 - cut)}" fill="${fill}" stroke-width="1"/>`);
}
drawing.push('  </defs>');

function line(from, to, options = '') {
  drawing.push(`  <path d="M${from}L${to}" ${options}/>`);
}

// Dimension ticks, labels and corner guides use the very same projection.
function dimension(length, at) {
  const [x, y] = at(0, 0), [x1, y1] = at(1, 0);
  const angle = (Math.atan((y1 - y) / (x1 - x)) * 180 / Math.PI).toFixed(2);
  line(at(0, 0), at(length, 0));
  for (let i = 0; i <= length; i++) {
    const size = i === 0 || i === length ? .22 : .10;
    line(at(i, -size), at(i, size));
  }
  drawing.push(`  <text transform="translate(${at(length / 2, -1.02)}) rotate(${angle})" fill="${ink}" stroke="none" text-anchor="middle" font-family="Menlo,monospace" font-size="14">${length} blocks</text>`);
}
drawing.push('  <g stroke-width="1.1">');
for (const x of [0, width]) line(point(x, 1, -1.6), point(x, 1, depth + 1.6), 'stroke-dasharray="9 5 1 5" opacity=".58"');
for (const z of [0, depth]) line(point(-1.6, 1, z), point(width + 1.6, 1, z), 'stroke-dasharray="9 5 1 5" opacity=".58"');
dimension(width, (t, y) => point(t, y + cut, depth + 1.5));
dimension(depth, (t, y) => point(width + 1.5, y + cut, t));
for (const [x, z] of [[0, depth], [width, 0], [width, depth]]) {
  line(point(x, -.55, z), point(x, 8.45, z), 'stroke-dasharray="6 6" opacity=".7"');
  drawing.push(`    <path d="M${point(x, 8.45, z)}m-5 0h10m-5-5v10"/>`);
}
drawing.push('  </g>');

// The fence is a four-pixel post with two rails reaching connected neighbors.
function fence(x, y, z, state) {
  function box(left, bottom, back, right, top, front) {
    const p = (u, v, w) => point(x + u / 16, y + v / 16, z + w / 16);
    const a = p(left, top, front), b = p(right, top, front), c = p(right, top, back);
    const d = p(right, bottom, front);
    drawing.push(`  <path fill="${paper}" d="M${a}L${b} ${d} ${p(left, bottom, front)}Z"/>`,
      `  <path fill="${shade}" d="M${b}L${c} ${p(right, bottom, back)} ${d}Z"/>`,
      `  <path fill="${paper}" d="M${a}L${b} ${c} ${p(left, top, back)}Z"/>`);
  }
  for (const v of [6, 12]) if (state.includes('west=true')) box(0, v, 7, 6, v + 3, 9);
  box(6, 0, 6, 10, 16, 10);
  for (const v of [6, 12]) if (state.includes('east=true')) box(10, v, 7, 16, v + 3, 9);
}

function exposed(x, y, z) {
  const neighbor = blocks.get([x, y, z].join(','));
  return !neighbor || /^(short_grass|oak_fence|oak_door|oak_stairs|spruce_trapdoor|spruce_slab)/.test(neighbor.state);
}

// Draw from far to near, omitting faces that touch another solid cell.
const order = ({ x, y, z }) => x + y + z;
for (const block of [...blocks.values()].sort((a, b) => order(a) - order(b))) {
  const { x, y, z, state } = block;
  const type = state.split('[')[0];
  const [u, v] = point(x + 1, y + 1, z + 1);
  const stamp = id => drawing.push(`  <use href="#${id}" x="${u}" y="${v}"/>`);
  if (type === 'spruce_slab') stamp(state.includes('top') ? 'eave' : 'course');
  else if (type === 'spruce_trapdoor') stamp('sill');
  else if (type === 'oak_stairs') {
    stamp('tread');
    stamp('riser');
  } else if (type === 'bricks' && y === 8) {
    stamp(tiles[type].front);
    stamp(tiles[type].side);
    stamp(chimney);
  } else if (type === 'glass' && y === 5 && z === 5) stamp(atticWindow);
  else if (type === 'oak_fence') fence(x, y, z, state);
  else if (type === 'short_grass') {
    drawing.push(`  <path d="M${point(x + .5, y, z + .5)}m-3 0-3-7m6 7v-11m3 11 4-7"/>`);
  } else if (type === 'oak_door') {
    stamp(state.includes('upper') ? doorTop : doorBase);
  } else {
    if (exposed(x, y, z + 1)) stamp(y === 0 ? 'ground-front' : tiles[type].front);
    if (exposed(x + 1, y, z)) stamp(y === 0 ? 'ground-side' : tiles[type].side);
    if (exposed(x, y + 1, z)) stamp(tiles[type].top);
  }
}
drawing.push('</svg>');
const svg = drawing.join('\n');
if (process.argv.includes('--tsv')) {
  for (const { x, y, z, state } of blocks.values()) console.log([x, y, z, 'minecraft:' + state].join('\t'));
} else {
  writeFileSync(new URL('../public/cottage.svg', import.meta.url), svg + '\n');
}
