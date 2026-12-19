import { requestJson } from './api.js';

interface CredentialDescriptorDto {
  type: string;
  id: string;
}

interface RegistrationOptionsDto {
  challenge: string;
  rp: { id?: string; name: string };
  user: { id: string; name: string; displayName: string };
  pubKeyCredParams: Array<{ type: string; alg: number }>;
  timeout?: number;
  attestation?: string;
  excludeCredentials?: CredentialDescriptorDto[];
  authenticatorSelection?: {
    authenticatorAttachment?: string;
    residentKey?: string;
    requireResidentKey?: boolean;
    userVerification?: string;
  };
}

interface AuthenticationOptionsDto {
  challenge: string;
  rpId: string;
  timeout?: number;
  allowCredentials?: CredentialDescriptorDto[];
  userVerification?: string;
}

export function base64UrlToBytes(value: string): Uint8Array<ArrayBuffer> {
  const normalized = value.replace(/-/g, '+').replace(/_/g, '/');
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

export function bytesToBase64Url(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function passkeysSupported(): boolean {
  return (
    typeof window !== 'undefined' &&
    typeof window.PublicKeyCredential !== 'undefined' &&
    typeof navigator.credentials !== 'undefined'
  );
}

function describeCredentialError(error: unknown): Error {
  if (error instanceof Error && error.name === 'NotAllowedError') {
    return new Error('Passkey 操作已取消或超时。');
  }
  if (error instanceof Error && error.message) return error;
  return new Error('当前浏览器不支持 Passkey。');
}

function toDescriptor(descriptor: CredentialDescriptorDto): PublicKeyCredentialDescriptor {
  return {
    type: 'public-key',
    id: base64UrlToBytes(descriptor.id),
  };
}

function toCreationOptions(options: RegistrationOptionsDto): PublicKeyCredentialCreationOptions {
  const selection = options.authenticatorSelection;
  const result: PublicKeyCredentialCreationOptions = {
    challenge: base64UrlToBytes(options.challenge),
    rp: { name: options.rp.name, ...(options.rp.id ? { id: options.rp.id } : {}) },
    user: {
      id: base64UrlToBytes(options.user.id),
      name: options.user.name,
      displayName: options.user.displayName,
    },
    pubKeyCredParams: options.pubKeyCredParams.map((item) => ({
      type: 'public-key',
      alg: item.alg,
    })),
    attestation: (options.attestation ?? 'none') as AttestationConveyancePreference,
    excludeCredentials: (options.excludeCredentials ?? []).map(toDescriptor),
  };
  if (typeof options.timeout === 'number') result.timeout = options.timeout;
  if (selection) {
    result.authenticatorSelection = {
      ...(selection.authenticatorAttachment
        ? {
            authenticatorAttachment:
              selection.authenticatorAttachment as AuthenticatorAttachment,
          }
        : {}),
      ...(selection.residentKey ? { residentKey: selection.residentKey as ResidentKeyRequirement } : {}),
      ...(typeof selection.requireResidentKey === 'boolean'
        ? { requireResidentKey: selection.requireResidentKey }
        : {}),
      ...(selection.userVerification
        ? { userVerification: selection.userVerification as UserVerificationRequirement }
        : {}),
    };
  }
  return result;
}

function toRequestOptions(options: AuthenticationOptionsDto): PublicKeyCredentialRequestOptions {
  const result: PublicKeyCredentialRequestOptions = {
    challenge: base64UrlToBytes(options.challenge),
    rpId: options.rpId,
    allowCredentials: (options.allowCredentials ?? []).map(toDescriptor),
    userVerification: (options.userVerification ?? 'preferred') as UserVerificationRequirement,
  };
  if (typeof options.timeout === 'number') result.timeout = options.timeout;
  return result;
}

/// 已登录后登记新的 passkey；返回后端记录的元数据。
export async function registerPasskey(label: string): Promise<{ credential_id: string; label: string | null }> {
  if (!passkeysSupported()) throw new Error('当前浏览器不支持 Passkey。');
  const options = await requestJson<RegistrationOptionsDto>('/cp/v1/account/passkeys/options', {
    method: 'POST',
  });
  let credential: Credential | null;
  try {
    credential = await navigator.credentials.create({ publicKey: toCreationOptions(options) });
  } catch (cause) {
    throw describeCredentialError(cause);
  }
  if (!(credential instanceof PublicKeyCredential)) throw new Error('Passkey 注册失败。');
  const response = credential.response as AuthenticatorAttestationResponse;
  return requestJson<{ credential_id: string; label: string | null }>('/cp/v1/account/passkeys', {
    body: {
      label,
      clientDataJSON: bytesToBase64Url(new Uint8Array(response.clientDataJSON)),
      attestationObject: bytesToBase64Url(new Uint8Array(response.attestationObject)),
    },
  });
}

/// 匿名 passkey 登录：成功后服务端建立会话。
export async function loginWithPasskey(email?: string): Promise<{ user_id: string }> {
  if (!passkeysSupported()) throw new Error('当前浏览器不支持 Passkey。');
  const options = await requestJson<AuthenticationOptionsDto>('/cp/v1/account/passkey/login/options', {
    body: email ? { email } : {},
  });
  let credential: Credential | null;
  try {
    credential = await navigator.credentials.get({ publicKey: toRequestOptions(options) });
  } catch (cause) {
    throw describeCredentialError(cause);
  }
  if (!(credential instanceof PublicKeyCredential)) throw new Error('Passkey 登录失败。');
  const response = credential.response as AuthenticatorAssertionResponse;
  return requestJson<{ user_id: string }>('/cp/v1/account/passkey/login/finish', {
    body: {
      id: bytesToBase64Url(new Uint8Array(credential.rawId)),
      clientDataJSON: bytesToBase64Url(new Uint8Array(response.clientDataJSON)),
      authenticatorData: bytesToBase64Url(new Uint8Array(response.authenticatorData)),
      signature: bytesToBase64Url(new Uint8Array(response.signature)),
    },
  });
}
