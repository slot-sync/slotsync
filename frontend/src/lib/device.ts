import { requestJson } from './api.js';

export interface DevicePermission {
  cid: string;
  read: boolean;
  write: boolean;
  grantedRead: boolean;
  grantedWrite: boolean;
  existing: boolean;
}

export interface DeviceAuthorizationContext {
  userCode: string;
  clientName: string;
  permissions: DevicePermission[];
  previouslyGranted: string[];
  policy: string | null;
}

export function fetchDeviceAuthorization(userCode: string): Promise<DeviceAuthorizationContext> {
  return requestJson<DeviceAuthorizationContext>(
    `/cp/v1/device/authorization?user_code=${encodeURIComponent(userCode)}`,
  );
}

export function decideDeviceAuthorization(
  action: 'approve' | 'deny',
  input: { userCode: string; scopes?: string[]; policy?: string | null },
): Promise<{ status: string }> {
  return requestJson<{ status: string }>(`/cp/v1/device/authorization/${action}`, {
    body: { user_code: input.userCode, scopes: input.scopes ?? [], policy: input.policy ?? null },
  });
}
