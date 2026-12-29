import { requestJson } from './api.js';

export interface SharedCid {
  id: string;
  ownerId: string;
  ownerEmail: string;
  cid: string;
  granteeId: string;
  granteeEmail: string;
  clientId: string;
  sidPrefix: string;
  canRead: boolean;
  canWrite: boolean;
  canDelete: boolean;
  createdAt: string;
}

export interface ShareAudit {
  id: string;
  action: 'GRANT' | 'REVOKE' | 'WRITE' | 'DELETE';
  actorId: string;
  ownerId: string;
  cid: string;
  granteeId: string | null;
  clientId: string | null;
  sid: string | null;
  version: number | null;
  incarnation: number | null;
  createdAt: string;
}

export interface ShareInput {
  email: string;
  clientId?: string;
  sidPrefix?: string;
  read?: boolean;
  write?: boolean;
  delete?: boolean;
}

function sharesPath(cid: string): string {
  return `/cp/v1/clients/${encodeURIComponent(cid)}/shares`;
}

export function listIncomingShares(): Promise<SharedCid[]> {
  return requestJson<SharedCid[]>('/cp/v1/shared');
}

export function listOutgoingShares(cid: string): Promise<SharedCid[]> {
  return requestJson<SharedCid[]>(sharesPath(cid));
}

export function grantShare(cid: string, input: ShareInput): Promise<SharedCid> {
  return requestJson<SharedCid>(sharesPath(cid), {
    body: {
      email: input.email,
      client_id: input.clientId ?? '',
      sid_prefix: input.sidPrefix ?? '',
      read: input.read ?? false,
      write: input.write ?? false,
      delete: input.delete ?? false,
    },
  });
}

export function revokeShare(cid: string, shareId: string): Promise<void> {
  return requestJson<void>(`${sharesPath(cid)}/${encodeURIComponent(shareId)}`, { method: 'DELETE' });
}

export function listShareAudit(cid: string): Promise<ShareAudit[]> {
  return requestJson<ShareAudit[]>(`${sharesPath(cid)}/audit`);
}

export function sharePermissions(share: Pick<SharedCid, 'canRead' | 'canWrite' | 'canDelete'>): string {
  const permissions: string[] = [];
  if (share.canRead) permissions.push('读取');
  if (share.canWrite) permissions.push('写入');
  if (share.canDelete) permissions.push('删除');
  return permissions.join(' / ');
}
