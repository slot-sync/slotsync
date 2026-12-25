/**
 * QR Code byte-mode encoder used for TOTP enrollment URIs.
 *
 * The encoder produces ISO/IEC 18004 QR symbols (versions 1–40) with error
 * correction level M. It runs entirely in the browser; the encoded text is
 * never sent anywhere by this module.
 *
 * Algorithm and level-M Reed–Solomon block table follow Kazuhiko Arase's
 * qrcode-generator (https://github.com/kazuhikoarase/qrcode-generator, MIT).
 */

interface QrBlock {
  readonly totalCount: number;
  readonly dataCount: number;
}

export interface QrCode {
  readonly version: number;
  /** Module count per side, excluding the quiet zone. */
  readonly size: number;
  /** `modules[row][column]`, where `true` is a dark module. */
  readonly modules: readonly (readonly boolean[])[];
}

export interface QrSvg {
  readonly version: number;
  /** Width and height of the square SVG viewBox, including the quiet zone. */
  readonly viewSize: number;
  /** SVG path data for all dark modules. */
  readonly path: string;
}

/** Reed-Solomon block definitions at error correction level M. */
const RS_BLOCKS_M: readonly (readonly number[])[] = [
  [1, 26, 16],
  [1, 44, 28],
  [1, 70, 44],
  [2, 50, 32],
  [2, 67, 43],
  [4, 43, 27],
  [4, 49, 31],
  [2, 60, 38, 2, 61, 39],
  [3, 58, 36, 2, 59, 37],
  [4, 69, 43, 1, 70, 44],
  [1, 80, 50, 4, 81, 51],
  [6, 58, 36, 2, 59, 37],
  [8, 59, 37, 1, 60, 38],
  [4, 64, 40, 5, 65, 41],
  [5, 65, 41, 5, 66, 42],
  [7, 73, 45, 3, 74, 46],
  [10, 74, 46, 1, 75, 47],
  [9, 69, 43, 4, 70, 44],
  [3, 70, 44, 11, 71, 45],
  [3, 67, 41, 13, 68, 42],
  [17, 68, 42],
  [17, 74, 46],
  [4, 75, 47, 14, 76, 48],
  [6, 73, 45, 14, 74, 46],
  [8, 75, 47, 13, 76, 48],
  [19, 74, 46, 4, 75, 47],
  [22, 73, 45, 3, 74, 46],
  [3, 73, 45, 23, 74, 46],
  [21, 73, 45, 7, 74, 46],
  [19, 75, 47, 10, 76, 48],
  [2, 74, 46, 29, 75, 47],
  [10, 74, 46, 23, 75, 47],
  [14, 74, 46, 21, 75, 47],
  [14, 74, 46, 23, 75, 47],
  [12, 75, 47, 26, 76, 48],
  [6, 75, 47, 34, 76, 48],
  [29, 74, 46, 14, 75, 47],
  [13, 74, 46, 32, 75, 47],
  [40, 75, 47, 7, 76, 48],
  [18, 75, 47, 31, 76, 48],
];

const ALIGNMENT_PATTERN_POSITIONS: readonly (readonly number[])[] = [
  [],
  [6, 18],
  [6, 22],
  [6, 26],
  [6, 30],
  [6, 34],
  [6, 22, 38],
  [6, 24, 42],
  [6, 26, 46],
  [6, 28, 50],
  [6, 30, 54],
  [6, 32, 58],
  [6, 34, 62],
  [6, 26, 46, 66],
  [6, 26, 48, 70],
  [6, 26, 50, 74],
  [6, 30, 54, 78],
  [6, 30, 56, 82],
  [6, 30, 58, 86],
  [6, 34, 62, 90],
  [6, 28, 50, 72, 94],
  [6, 26, 50, 74, 98],
  [6, 30, 54, 78, 102],
  [6, 28, 54, 80, 106],
  [6, 32, 58, 84, 110],
  [6, 30, 58, 86, 114],
  [6, 34, 62, 90, 118],
  [6, 26, 50, 74, 98, 122],
  [6, 30, 54, 78, 102, 126],
  [6, 26, 52, 78, 104, 130],
  [6, 30, 56, 82, 108, 134],
  [6, 34, 60, 86, 112, 138],
  [6, 30, 58, 86, 114, 142],
  [6, 34, 62, 90, 118, 146],
  [6, 30, 54, 78, 102, 126, 150],
  [6, 24, 50, 76, 102, 128, 154],
  [6, 28, 54, 80, 106, 132, 158],
  [6, 32, 58, 84, 110, 136, 162],
  [6, 26, 54, 82, 110, 138, 166],
  [6, 30, 58, 86, 114, 142, 170],
];

const FORMAT_GENERATOR = 0x537;
const FORMAT_MASK = 0x5412;
const VERSION_GENERATOR = 0x1f25;

function bitLength(value: number): number {
  let length = 0;
  for (let rest = value; rest !== 0; rest >>>= 1) length += 1;
  return length;
}

function bchRemainder(value: number, generator: number): number {
  let remainder = value;
  const generatorLength = bitLength(generator);
  while (bitLength(remainder) >= generatorLength) {
    remainder ^= generator << (bitLength(remainder) - generatorLength);
  }
  return remainder;
}

function formatBits(data: number): number {
  return ((data << 10) | bchRemainder(data << 10, FORMAT_GENERATOR)) ^ FORMAT_MASK;
}

function versionBits(version: number): number {
  return (version << 12) | bchRemainder(version << 12, VERSION_GENERATOR);
}

function blocksFor(version: number): QrBlock[] {
  const definition = RS_BLOCKS_M[version - 1];
  if (definition === undefined) throw new RangeError(`不支持的二维码版本：${version}`);
  const blocks: QrBlock[] = [];
  for (let i = 0; i < definition.length; i += 3) {
    const count = definition[i] ?? 0;
    const totalCount = definition[i + 1] ?? 0;
    const dataCount = definition[i + 2] ?? 0;
    for (let n = 0; n < count; n += 1) blocks.push({ totalCount, dataCount });
  }
  return blocks;
}

function dataCapacity(version: number): number {
  return blocksFor(version).reduce((total, block) => total + block.dataCount, 0) * 8;
}

function selectVersion(byteLength: number): number {
  for (let version = 1; version <= 40; version += 1) {
    const countBits = version <= 9 ? 8 : 16;
    if (byteLength >= 1 << countBits) continue;
    if (4 + countBits + byteLength * 8 <= dataCapacity(version)) return version;
  }
  throw new RangeError('二维码内容过长，无法编码。');
}

function encodeDataBits(bytes: Uint8Array, version: number): number[] {
  const countBits = version <= 9 ? 8 : 16;
  const capacity = dataCapacity(version);
  const bits: number[] = [];
  const append = (value: number, length: number): void => {
    for (let i = length - 1; i >= 0; i -= 1) bits.push((value >>> i) & 1);
  };

  append(0b0100, 4);
  append(bytes.length, countBits);
  for (const byte of bytes) append(byte, 8);
  if (bits.length > capacity) throw new RangeError('二维码数据超出容量。');

  if (bits.length + 4 <= capacity) append(0, 4);
  while (bits.length % 8 !== 0) bits.push(0);

  const data: number[] = [];
  for (let i = 0; i < bits.length; i += 8) {
    let byte = 0;
    for (let j = 0; j < 8; j += 1) byte = (byte << 1) | (bits[i + j] ?? 0);
    data.push(byte);
  }
  let pad = 0xec;
  while (data.length < capacity / 8) {
    data.push(pad);
    pad ^= 0xec ^ 0x11;
  }
  return data;
}

// GF(256) with the QR Code primitive polynomial x^8 + x^4 + x^3 + x^2 + 1.
const GF_EXP: number[] = new Array<number>(512).fill(0);
const GF_LOG: number[] = new Array<number>(256).fill(0);
{
  let value = 1;
  for (let i = 0; i < 255; i += 1) {
    GF_EXP[i] = value;
    GF_LOG[value] = i;
    value <<= 1;
    if ((value & 0x100) !== 0) value ^= 0x11d;
  }
  for (let i = 255; i < 512; i += 1) GF_EXP[i] = GF_EXP[i - 255] ?? 0;
}

function gfMultiply(left: number, right: number): number {
  if (left === 0 || right === 0) return 0;
  return GF_EXP[(GF_LOG[left] ?? 0) + (GF_LOG[right] ?? 0)] ?? 0;
}

function generatorPolynomial(degree: number): number[] {
  let polynomial: number[] = [1];
  for (let i = 0; i < degree; i += 1) {
    const next = new Array<number>(polynomial.length + 1).fill(0);
    const root = GF_EXP[i] ?? 0;
    for (let j = 0; j < polynomial.length; j += 1) {
      const coefficient = polynomial[j] ?? 0;
      next[j] = (next[j] ?? 0) ^ coefficient;
      next[j + 1] = (next[j + 1] ?? 0) ^ gfMultiply(coefficient, root);
    }
    polynomial = next;
  }
  return polynomial;
}

function errorCorrection(data: readonly number[], generator: readonly number[]): number[] {
  const degree = generator.length - 1;
  const remainder = new Array<number>(degree).fill(0);
  for (const byte of data) {
    const factor = byte ^ (remainder[0] ?? 0);
    for (let i = 0; i < degree - 1; i += 1) remainder[i] = remainder[i + 1] ?? 0;
    remainder[degree - 1] = 0;
    for (let i = 0; i < degree; i += 1) {
      remainder[i] = (remainder[i] ?? 0) ^ gfMultiply(generator[i + 1] ?? 0, factor);
    }
  }
  return remainder;
}

function addErrorCorrection(data: readonly number[], version: number): number[] {
  const blocks = blocksFor(version);
  const dataBlocks: number[][] = [];
  const ecBlocks: number[][] = [];
  let offset = 0;
  let maxData = 0;
  let maxEc = 0;
  for (const block of blocks) {
    const dataBlock = data.slice(offset, offset + block.dataCount);
    offset += block.dataCount;
    const ecCount = block.totalCount - block.dataCount;
    const ecBlock = errorCorrection(dataBlock, generatorPolynomial(ecCount));
    dataBlocks.push(dataBlock);
    ecBlocks.push(ecBlock);
    maxData = Math.max(maxData, dataBlock.length);
    maxEc = Math.max(maxEc, ecBlock.length);
  }

  const result: number[] = [];
  for (let i = 0; i < maxData; i += 1) {
    for (const block of dataBlocks) {
      const value = block[i];
      if (value !== undefined) result.push(value);
    }
  }
  for (let i = 0; i < maxEc; i += 1) {
    for (const block of ecBlocks) {
      const value = block[i];
      if (value !== undefined) result.push(value);
    }
  }
  return result;
}

type Modules = (boolean | null)[][];

function drawFinder(modules: Modules, row: number, col: number): void {
  const size = modules.length;
  for (let r = -1; r <= 7; r += 1) {
    for (let c = -1; c <= 7; c += 1) {
      const y = row + r;
      const x = col + c;
      if (y < 0 || y >= size || x < 0 || x >= size) continue;
      modules[y]![x] =
        (r >= 0 && r <= 6 && (c === 0 || c === 6)) ||
        (c >= 0 && c <= 6 && (r === 0 || r === 6)) ||
        (r >= 2 && r <= 4 && c >= 2 && c <= 4);
    }
  }
}

function drawAlignment(modules: Modules, version: number): void {
  for (const row of ALIGNMENT_PATTERN_POSITIONS[version - 1] ?? []) {
    for (const col of ALIGNMENT_PATTERN_POSITIONS[version - 1] ?? []) {
      if (modules[row]![col] !== null) continue;
      for (let r = -2; r <= 2; r += 1) {
        for (let c = -2; c <= 2; c += 1) {
          modules[row + r]![col + c] = r === -2 || r === 2 || c === -2 || c === 2 || (r === 0 && c === 0);
        }
      }
    }
  }
}

function drawTiming(modules: Modules): void {
  const size = modules.length;
  for (let r = 8; r < size - 8; r += 1) {
    if (modules[r]![6] === null) modules[r]![6] = r % 2 === 0;
  }
  for (let c = 8; c < size - 8; c += 1) {
    if (modules[6]![c] === null) modules[6]![c] = c % 2 === 0;
  }
}

function drawFormatInfo(modules: Modules, mask: number, test: boolean): void {
  const size = modules.length;
  // Level M has the two-bit error correction indicator 00.
  const bits = formatBits((0b00 << 3) | mask);
  const bit = (index: number): boolean => !test && ((bits >>> index) & 1) === 1;

  for (let i = 0; i < 15; i += 1) {
    const dark = bit(i);
    if (i < 6) modules[i]![8] = dark;
    else if (i < 8) modules[i + 1]![8] = dark;
    else modules[size - 15 + i]![8] = dark;
  }

  for (let i = 0; i < 15; i += 1) {
    const dark = bit(i);
    if (i < 8) modules[8]![size - i - 1] = dark;
    else if (i === 8) modules[8]![7] = dark;
    else modules[8]![15 - i - 1] = dark;
  }
  modules[size - 8]![8] = !test;
}

function drawVersionInfo(modules: Modules, version: number, test: boolean): void {
  if (version < 7) return;
  const size = modules.length;
  const bits = versionBits(version);
  for (let i = 0; i < 18; i += 1) {
    const dark = !test && ((bits >>> i) & 1) === 1;
    modules[Math.floor(i / 3)]![(i % 3) + size - 11] = dark;
    modules[(i % 3) + size - 11]![Math.floor(i / 3)] = dark;
  }
}

function isMasked(mask: number, row: number, col: number): boolean {
  switch (mask) {
    case 0:
      return (row + col) % 2 === 0;
    case 1:
      return row % 2 === 0;
    case 2:
      return col % 3 === 0;
    case 3:
      return (row + col) % 3 === 0;
    case 4:
      return (Math.floor(row / 2) + Math.floor(col / 3)) % 2 === 0;
    case 5:
      return ((row * col) % 2) + ((row * col) % 3) === 0;
    case 6:
      return (((row * col) % 2) + ((row * col) % 3)) % 2 === 0;
    case 7:
      return (((row * col) % 3) + ((row + col) % 2)) % 2 === 0;
    default:
      throw new RangeError(`无效的二维码掩码：${mask}`);
  }
}

function drawCodewords(modules: Modules, codewords: readonly number[], mask: number): void {
  const size = modules.length;
  let upward = true;
  let row = size - 1;
  let bitIndex = 7;
  let byteIndex = 0;

  for (let col = size - 1; col > 0; col -= 2) {
    if (col === 6) col -= 1;
    for (;;) {
      for (let offset = 0; offset < 2; offset += 1) {
        const x = col - offset;
        if (modules[row]![x] !== null) continue;
        let dark = ((codewords[byteIndex] ?? 0) >>> bitIndex & 1) === 1;
        if (isMasked(mask, row, x)) dark = !dark;
        modules[row]![x] = dark;
        bitIndex -= 1;
        if (bitIndex < 0) {
          byteIndex += 1;
          bitIndex = 7;
        }
      }
      row += upward ? -1 : 1;
      if (row < 0 || row >= size) {
        row -= upward ? -1 : 1;
        upward = !upward;
        break;
      }
    }
  }
}

function drawQr(version: number, codewords: readonly number[], mask: number, test: boolean): Modules {
  const size = version * 4 + 17;
  const modules: Modules = Array.from({ length: size }, () => new Array<boolean | null>(size).fill(null));
  drawFinder(modules, 0, 0);
  drawFinder(modules, 0, size - 7);
  drawFinder(modules, size - 7, 0);
  drawAlignment(modules, version);
  drawTiming(modules);
  drawFormatInfo(modules, mask, test);
  drawVersionInfo(modules, version, test);
  drawCodewords(modules, codewords, mask);
  return modules;
}

/** Penalty score matching the QR generator this encoder is tested against. */
function lostPoint(qr: readonly (readonly boolean[])[]): number {
  const size = qr.length;
  let lost = 0;

  for (let row = 0; row < size; row += 1) {
    for (let col = 0; col < size; col += 1) {
      let same = 0;
      const dark = qr[row]![col];
      for (let r = -1; r <= 1; r += 1) {
        for (let c = -1; c <= 1; c += 1) {
          if (r === 0 && c === 0) continue;
          const y = row + r;
          const x = col + c;
          if (y < 0 || y >= size || x < 0 || x >= size) continue;
          if (qr[y]![x] === dark) same += 1;
        }
      }
      if (same > 5) lost += 3 + same - 5;
    }
  }

  for (let row = 0; row < size - 1; row += 1) {
    for (let col = 0; col < size - 1; col += 1) {
      const count =
        Number(qr[row]![col]) +
        Number(qr[row + 1]![col]) +
        Number(qr[row]![col + 1]) +
        Number(qr[row + 1]![col + 1]);
      if (count === 0 || count === 4) lost += 3;
    }
  }

  for (let row = 0; row < size; row += 1) {
    for (let col = 0; col < size - 6; col += 1) {
      if (
        qr[row]![col] === true &&
        qr[row]![col + 1] === false &&
        qr[row]![col + 2] === true &&
        qr[row]![col + 3] === true &&
        qr[row]![col + 4] === true &&
        qr[row]![col + 5] === false &&
        qr[row]![col + 6] === true
      ) {
        lost += 40;
      }
    }
  }
  for (let col = 0; col < size; col += 1) {
    for (let row = 0; row < size - 6; row += 1) {
      if (
        qr[row]![col] === true &&
        qr[row + 1]![col] === false &&
        qr[row + 2]![col] === true &&
        qr[row + 3]![col] === true &&
        qr[row + 4]![col] === true &&
        qr[row + 5]![col] === false &&
        qr[row + 6]![col] === true
      ) {
        lost += 40;
      }
    }
  }

  let dark = 0;
  for (const row of qr) for (const cell of row) if (cell) dark += 1;
  const ratio = Math.abs((100 * dark) / size / size - 50) / 5;
  lost += ratio * 10;
  return lost;
}

/**
 * Encode text as a QR Code using byte mode and error correction level M.
 * Throws `RangeError` when the text is too long to fit in a version 40 symbol.
 */
export function encodeQr(text: string): QrCode {
  const bytes = new TextEncoder().encode(text);
  const version = selectVersion(bytes.length);
  const data = encodeDataBits(bytes, version);
  const codewords = addErrorCorrection(data, version);

  let bestMask = 0;
  let lowestPenalty = Number.POSITIVE_INFINITY;
  for (let mask = 0; mask < 8; mask += 1) {
    const candidate = drawQr(version, codewords, mask, true).map((row) => row.map((cell) => cell === true));
    const penalty = lostPoint(candidate);
    if (penalty < lowestPenalty) {
      lowestPenalty = penalty;
      bestMask = mask;
    }
  }

  const modules = drawQr(version, codewords, bestMask, false).map((row) => row.map((cell) => cell === true));
  return { version, size: modules.length, modules };
}

/**
 * Build the SVG viewBox size and a dark-module path for a QR symbol.
 * The theme-independent black-on-transparent path should be placed on a light
 * background so that scanners always see sufficient contrast.
 */
export function qrSvg(code: QrCode, quietZone = 4): QrSvg {
  const viewSize = code.size + quietZone * 2;
  const segments: string[] = [];
  for (let row = 0; row < code.size; row += 1) {
    for (let col = 0; col < code.size; col += 1) {
      if (code.modules[row]?.[col]) segments.push(`M${col + quietZone} ${row + quietZone}h1v1h-1z`);
    }
  }
  return { version: code.version, viewSize, path: segments.join('') };
}
