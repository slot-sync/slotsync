<script lang="ts">
  import { formatDateTime, revokeSession, shortId, type SessionInfo } from '../lib/control.js';

  interface Props {
    sessions: SessionInfo[];
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { sessions, onChanged, onError }: Props = $props();

  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  async function revoke(session: SessionInfo): Promise<void> {
    if (!window.confirm('结束该会话？对应设备需要重新登录。')) return;
    error = null;
    notice = null;
    busy = session.id;
    try {
      await revokeSession(session.id);
      notice = '会话已结束。';
      await onChanged();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }
</script>

<div class="panel-stack">
  {#if error}
    <p class="message message--error" role="alert">{error}</p>
  {/if}
  {#if notice}
    <p class="message message--success" role="status">{notice}</p>
  {/if}
  <section class="panel-card">
    <div class="panel-card__head">
      <h2>已登录设备</h2>
      <span class="muted">{sessions.length} 个会话</span>
    </div>
    <p class="hint">
      这些是当前账号在浏览器中的登录会话。若发现陌生设备，请结束会话并修改密码。
    </p>
    {#if sessions.length === 0}
      <p class="muted">当前没有其他会话。</p>
    {:else}
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>会话</th>
              <th>User-Agent</th>
              <th>创建时间</th>
              <th>最近使用</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {#each sessions as session (session.id)}
              <tr>
                <td class="mono" title={session.id}>{shortId(session.id, 10)}</td>
                <td class="user-agent" title={session.user_agent ?? ''}>{session.user_agent || '—'}</td>
                <td>{formatDateTime(session.created_at)}</td>
                <td>{formatDateTime(session.last_used_at)}</td>
                <td>
                  <button
                    class="button--small button--danger"
                    type="button"
                    disabled={busy !== null}
                    onclick={() => revoke(session)}
                  >
                    {busy === session.id ? '结束中…' : '结束会话'}
                  </button>
                </td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
    {/if}
  </section>
</div>
