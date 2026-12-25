import { createHash } from 'node:crypto';
import { describe, expect, it } from 'vitest';
import { encodeQr, qrSvg } from '../src/lib/qr.js';

const HELLO_MATRIX = [
  '111111100000001111111',
  '100000100101101000001',
  '101110101011101011101',
  '101110101010101011101',
  '101110101010101011101',
  '100000101001001000001',
  '111111101010101111111',
  '000000001010000000000',
  '101111100011001111100',
  '111010010011111001101',
  '011010100000101101110',
  '000011010001111001100',
  '010100111100100100001',
  '000000001110100101001',
  '111111100101010010110',
  '100000101010000111110',
  '101110101101010010010',
  '101110101101111101000',
  '101110101000101100100',
  '100000100101111011100',
  '111111101000100010010',
];

function matrixRows(text: string): string[] {
  return encodeQr(text).modules.map((row) => row.map((dark) => (dark ? '1' : '0')).join(''));
}

describe('TOTP QR encoder', () => {
  it('matches the published 1-M "hello" QR Code matrix', () => {
    const code = encodeQr('hello');
    expect(code.version).toBe(1);
    expect(code.size).toBe(21);
    expect(matrixRows('hello')).toEqual(HELLO_MATRIX);
    // The three position finders have dark borders and a light separator.
    expect(code.modules[0]?.slice(0, 7)).toEqual([true, true, true, true, true, true, true]);
    expect(code.modules[7]?.slice(0, 7)).toEqual([false, false, false, false, false, false, false]);
  });

  it.each([
    {
      text: 'otpauth://totp/SlotSync:alice%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=SlotSync',
      version: 5,
      hash: 'ee54e77f44562f1cd7b09b7ecf5a2c0f06737d0cb5ae7406675c08eebeb33d38',
    },
    {
      text: 'x'.repeat(300),
      version: 13,
      hash: '0dde90aaf0e932eefc8d91efa3758f9fbfd0185edfc7308242c467729ab52406',
    },
    {
      text: 'y'.repeat(700),
      version: 21,
      hash: '28fd5df55e3868ce0d9ec0ddb298294b7a9e5e184810bbfe650117a49abae69e',
    },
    {
      text: 'z'.repeat(1500),
      version: 32,
      hash: 'f75a9a625a4b2034dc89514d42bd227da72044e9d1a533198524f45e9a5e2ff4',
    },
    {
      text: 'q'.repeat(2300),
      version: 40,
      hash: '9c77feee3c2a69ba9eb6cd6b027073ac5ed5a2449f44b8e81ec560da7d4ea132',
    },
  ])('matches a known vector at version $version', ({ text, version, hash }) => {
    const rows = matrixRows(text);
    expect(encodeQr(text).version).toBe(version);
    expect(encodeQr(text).size).toBe(version * 4 + 17);
    expect(createHash('sha256').update(rows.join('\n')).digest('hex')).toBe(hash);
  });

  it('chooses the smallest version that fits the byte payload', () => {
    expect(encodeQr('a'.repeat(14)).version).toBe(1);
    expect(encodeQr('a'.repeat(15)).version).toBe(2);
    expect(encodeQr('a'.repeat(180)).version).toBe(9);
    expect(encodeQr('a'.repeat(181)).version).toBe(10);
    expect(encodeQr('a'.repeat(213)).version).toBe(10);
    expect(encodeQr('a'.repeat(214)).version).toBe(11);
    expect(encodeQr('你好').version).toBe(1);
  });

  it('rejects payloads too large for a version 40 symbol', () => {
    expect(() => encodeQr('a'.repeat(2332))).toThrow('二维码内容过长');
  });

  it('includes a four-module quiet zone and only emits dark modules in the SVG path', () => {
    const code = encodeQr('hello');
    const svg = qrSvg(code);
    expect(svg.version).toBe(1);
    expect(svg.viewSize).toBe(code.size + 8);
    const darkCount = code.modules.flat().filter(Boolean).length;
    expect(svg.path.match(/M/g)).toHaveLength(darkCount);
    expect(svg.path.startsWith('M4 4h1v1h-1z')).toBe(true);
    expect(svg.path).not.toMatch(/M[0-3] /);
  });
});
