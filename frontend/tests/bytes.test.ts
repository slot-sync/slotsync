import { describe, expect, it } from 'vitest';

import {
  base64ToBytes,
  bytesToBase64,
  bytesToHex,
  decodeUtf8,
  describeValue,
  detectEncoding,
  encodeForView,
  hexDump,
  hexToBytes,
  parseEditedValue,
} from '../src/lib/bytes.js';

const encoder = new TextEncoder();

describe('bytes views', () => {
  it('detects UTF-8 text and rejects binary', () => {
    const text = encoder.encode('你好 slot');
    expect(detectEncoding(text)).toBe('text');
    expect(decodeUtf8(text)).toBe('你好 slot');

    const binary = new Uint8Array([0xff, 0xfe, 0x00, 0x80]);
    expect(detectEncoding(binary)).toBe('hex');
    expect(decodeUtf8(binary)).toBeNull();
  });

  it('round-trips base64 including padding', () => {
    const bytes = new Uint8Array([0, 1, 2, 250, 255]);
    expect(base64ToBytes(bytesToBase64(bytes))).toEqual(bytes);
    expect(base64ToBytes('AAEC')).toEqual(new Uint8Array([0, 1, 2]));
    expect(() => base64ToBytes('not base64!')).toThrow(/Base64/);
    expect(() => base64ToBytes('abcde')).toThrow(/Base64/);
  });

  it('round-trips hex and tolerates separators and 0x prefixes', () => {
    const bytes = new Uint8Array([0x00, 0x0f, 0x10, 0xff]);
    expect(hexToBytes(bytesToHex(bytes))).toEqual(bytes);
    expect(hexToBytes('0x00 0f:10-ff')).toEqual(bytes);
    expect(hexToBytes('00\n0f\t10 ff')).toEqual(bytes);
    expect(hexToBytes('')).toEqual(new Uint8Array());
  });

  it('rejects malformed hex instead of writing corrupted bytes', () => {
    expect(() => hexToBytes('0')).toThrow(/完整的字节/);
    expect(() => hexToBytes('zz')).toThrow(/非十六进制/);
    expect(() => hexToBytes('00 1')).toThrow();
  });

  it('keeps an empty value writable as zero bytes', () => {
    expect(parseEditedValue('', 'hex')).toEqual(new Uint8Array());
    expect(parseEditedValue('   ', 'base64')).toEqual(new Uint8Array());
    expect(parseEditedValue('', 'text')).toBe('');
  });

  it('encodes one byte string for every view', () => {
    const bytes = encoder.encode('abc');
    expect(encodeForView(bytes, 'text')).toBe('abc');
    expect(encodeForView(bytes, 'hex')).toBe('61 62 63');
    expect(encodeForView(bytes, 'base64')).toBe('YWJj');
  });

  it('formats a hex dump with offsets and an ascii column', () => {
    const dump = hexDump(encoder.encode('abcdefghijklmnopq'));
    const lines = dump.split('\n');
    expect(lines).toHaveLength(2);
    expect(lines[0]).toBe('00000000  61 62 63 64 65 66 67 68 69 6a 6b 6c 6d 6e 6f 70  |abcdefghijklmnop|');
    expect(lines[1]).toContain('00000010');
    expect(lines[1]).toContain('|q|');
    expect(hexDump(new Uint8Array())).toBe('(空值，0 字节)');
  });

  it('masks non-printable bytes in the ascii column', () => {
    expect(hexDump(new Uint8Array([0x00, 0x41]))).toContain('|.A|');
  });

  it('describes size and kind', () => {
    expect(describeValue(encoder.encode('abc'))).toBe('3 字节 · UTF-8 文本');
    expect(describeValue(new Uint8Array([0xff]))).toBe('1 字节 · 二进制');
    expect(describeValue(null)).toBe('槽位不存在或已删除');
  });
});
