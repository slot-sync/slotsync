/// 浏览器侧的 WebAuthn 小工具：只做三件事——base64url 转换、登记一枚 passkey、
/// 用一枚 passkey 登录。挑战值和凭证 id 都由后端以 base64url 下发，这里负责和
/// `navigator.credentials` 需要的 ArrayBuffer 互转。

export function base64UrlToBytes(text) {
  const normalized = text.replace(/-/g, '+').replace(/_/g, '/');
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

export function bytesToBase64Url(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = '';
  for (let i = 0; i < view.length; i += 1) binary += String.fromCharCode(view[i]);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function passkeysSupported() {
  return typeof window !== 'undefined'
    && typeof window.PublicKeyCredential !== 'undefined'
    && !!navigator.credentials;
}

/// 登记：后端给选项，浏览器调用认证器，把结果（clientDataJSON + attestationObject）送回后端校验。
export async function registerPasskey(cp, label) {
  const options = await cp('/account/passkeys/options', { method: 'POST' });
  const publicKey = {
    challenge: base64UrlToBytes(options.challenge),
    rp: { id: options.rp.id, name: options.rp.name },
    user: {
      id: base64UrlToBytes(options.user.id),
      name: options.user.name,
      displayName: options.user.displayName
    },
    pubKeyCredParams: (options.pubKeyCredParams || []).map((param) => ({ type: param.type, alg: param.alg })),
    timeout: options.timeout,
    attestation: options.attestation || 'none',
    authenticatorSelection: options.authenticatorSelection || undefined,
    excludeCredentials: (options.excludeCredentials || []).map((descriptor) => ({
      type: descriptor.type,
      id: base64UrlToBytes(descriptor.id)
    }))
  };
  const credential = await navigator.credentials.create({ publicKey });
  return cp('/account/passkeys', {
    method: 'POST',
    body: {
      label: label || '',
      clientDataJSON: bytesToBase64Url(credential.response.clientDataJSON),
      attestationObject: bytesToBase64Url(credential.response.attestationObject)
    }
  });
}

/// 登录：可选的邮箱只用于让浏览器先筛选凭证；不回传邮箱也能走可发现凭证。
export async function loginWithPasskey(cp, email) {
  const options = await cp('/account/passkey/login/options', {
    method: 'POST',
    body: email ? { email } : {}
  });
  const publicKey = {
    challenge: base64UrlToBytes(options.challenge),
    rpId: options.rpId,
    timeout: options.timeout,
    userVerification: options.userVerification || 'preferred',
    allowCredentials: (options.allowCredentials || []).map((descriptor) => ({
      type: descriptor.type,
      id: base64UrlToBytes(descriptor.id)
    }))
  };
  const assertion = await navigator.credentials.get({ publicKey });
  return cp('/account/passkey/login/finish', {
    method: 'POST',
    body: {
      id: assertion.id,
      clientDataJSON: bytesToBase64Url(assertion.response.clientDataJSON),
      authenticatorData: bytesToBase64Url(assertion.response.authenticatorData),
      signature: bytesToBase64Url(assertion.response.signature)
    }
  });
}
