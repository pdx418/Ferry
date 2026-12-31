// Canonical, unpadded base64url on the wire. Never normalize identifiers implicitly.
export function encode(bytes) {
  let raw = '';
  for (let i = 0; i < bytes.length; i += 8192) {
    raw += String.fromCharCode(...bytes.subarray(i, i + 8192));
  }
  return btoa(raw).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

export function decode(value, size) {
  if (typeof value !== 'string' || (size && value.length !== Math.ceil(size * 4 / 3)) ||
      value.length % 4 === 1 || !/^[\w-]+$/.test(value)) {
    throw new Error('invalid encoding');
  }
  const raw = atob(value.replaceAll('-', '+').replaceAll('_', '/'));
  const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
  if (encode(bytes) !== value) throw new Error('non-canonical encoding');
  return bytes;
}

export function isKey(value, size) {
  try {
    decode(value, size);
    return true;
  } catch {
    return false;
  }
}

export const idOK = value => isKey(value, 16);
