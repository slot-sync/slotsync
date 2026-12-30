/// slot 值是不透明字节：这里统一文本/Hex/Base64 三种视图之间的转换（#49）。
/// 视图切换与保存都先回到字节，避免不同编码之间直接互转丢失信息。

export type ValueEncoding = 'text' | 'hex' | 'base64';

/// 严格 UTF-8 解码：有任何非法序列就返回 null（该值按二进制处理）。
export function decodeUtf8(bytes: Uint8Array): string | null {
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    return null;
  }
}

/// 默认展示方式：合法 UTF-8 当文本，否则按二进制给 Hex。
export function detectEncoding(bytes: Uint8Array): ValueEncoding {
  return decodeUtf8(bytes) === null ? 'hex' : 'text';
}

export function bytesToBase64(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

export function base64ToBytes(value: string): Uint8Array {
  const compact = value.replace(/\s+/g, '');
  if (compact.length % 4 === 1 || !/^[A-Za-z0-9+/]*={0,2}$/.test(compact)) {
    throw new Error('Base64 内容不合法。');
  }
  try {
    const binary = atob(compact);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
    return bytes;
  } catch {
    throw new Error('Base64 内容不合法。');
  }
}

/// 编辑态 Hex：两位一组、空格分隔，便于直接修改。
export function bytesToHex(bytes: Uint8Array): string {
  return Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join(' ');
}

/// 接受空格/换行/冒号/连字符分隔与可选 `0x` 前缀；忽略所有分隔符。
export function hexToBytes(value: string): Uint8Array {
  const compact = value.replace(/0x/gi, '').replace(/[\s:_-]/g, '');
  if (compact.length === 0) return new Uint8Array();
  if (!/^[0-9a-fA-F]+$/.test(compact)) throw new Error('Hex 内容包含非十六进制字符。');
  if (compact.length % 2 !== 0) throw new Error('Hex 内容必须是完整的字节（两位十六进制一个字节）。');
  const bytes = new Uint8Array(compact.length / 2);
  for (let i = 0; i < bytes.length; i += 1) {
    bytes[i] = Number.parseInt(compact.slice(i * 2, i * 2 + 2), 16);
  }
  return bytes;
}

/// 只读预览用的传统 hexdump：偏移 + 16 字节/行 + ASCII 栏。
export function hexDump(bytes: Uint8Array, width = 16): string {
  if (bytes.length === 0) return '(空值，0 字节)';
  const lines: string[] = [];
  for (let offset = 0; offset < bytes.length; offset += width) {
    const chunk = bytes.subarray(offset, Math.min(offset + width, bytes.length));
    const hex = Array.from(chunk, (byte) => byte.toString(16).padStart(2, '0'))
      .join(' ')
      .padEnd(width * 3 - 1, ' ');
    const ascii = Array.from(chunk, (byte) =>
      byte >= 0x20 && byte <= 0x7e ? String.fromCharCode(byte) : '.',
    ).join('');
    lines.push(`${offset.toString(16).padStart(8, '0')}  ${hex}  |${ascii}|`);
  }
  return lines.join('\n');
}

export function encodeForView(bytes: Uint8Array, encoding: ValueEncoding): string {
  if (encoding === 'text') return decodeUtf8(bytes) ?? bytesToHex(bytes);
  if (encoding === 'hex') return bytesToHex(bytes);
  return bytesToBase64(bytes);
}

/// 把编辑器内容还原成字节。文本返回字符串（SDK 的 `Value = string | Uint8Array`），
/// 其余两种返回原始字节；非法输入抛错，由调用方展示。
export function parseEditedValue(text: string, encoding: ValueEncoding): string | Uint8Array {
  if (encoding === 'text') return text;
  if (encoding === 'hex') return hexToBytes(text);
  return base64ToBytes(text);
}

export function describeValue(bytes: Uint8Array | null): string {
  if (bytes === null) return '槽位不存在或已删除';
  const kind = decodeUtf8(bytes) === null ? '二进制' : 'UTF-8 文本';
  return `${bytes.length} 字节 · ${kind}`;
}
