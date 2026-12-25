<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import { formatBytes, formatDateTime, shortId } from '../lib/control.js';
  import {
    describeAdminError,
    getAdminCalibration,
    getAdminSettings,
    listAdminUserCids,
    listAdminUsers,
    parseQuotaInput,
    runAdminCalibration,
    setAdminRole,
    setCidQuota,
    setUserQuota,
    updateAdminSettings,
    type AdminCalibrationReport,
    type AdminCid,
    type AdminSetting,
    type AdminUser,
  } from '../lib/admin.js';

  interface Props {
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { onChanged, onError }: Props = $props();

  const SETTING_LABELS: Record<string, string> = {
    'quota.max-object-bytes': '单个槽位（slot）写入上限',
    'quota.max-user-bytes': '用户默认字节配额',
    'quota.max-cid-bytes': '单个 cid 默认字节配额',
  };

  let users = $state<AdminUser[]>([]);
  let settings = $state<AdminSetting[]>([]);
  let calibration = $state<AdminCalibrationReport | null>(null);
  let loading = $state(true);
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let quotaDrafts = $state<Record<string, string>>({});
  let settingDrafts = $state<Record<string, string>>({});
  let cidOwnerId = $state<string | null>(null);
  let cids = $state<AdminCid[]>([]);
  let cidDrafts = $state<Record<string, string>>({});
  let cidsLoading = $state(false);

  let cidOwner = $derived(users.find((user) => user.user_id === cidOwnerId) ?? null);

  /// 管理员操作的业务错误（最后一位管理员、未知参数、非法配额）由本页翻译；
  /// 401 与邮箱验证类错误交给 Dashboard 统一处理（跳登录页 / 弹验证模态）。
  function describeError(cause: unknown): string {
    if (cause instanceof ApiError && (cause.status === 401 || cause.code === 'email_verification_required')) {
      return onError(cause);
    }
    return describeAdminError(cause);
  }

  function seedUserDrafts(list: AdminUser[]): Record<string, string> {
    const drafts: Record<string, string> = {};
    for (const user of list) {
      drafts[user.user_id] = user.quota_override_bytes === null ? '' : String(user.quota_override_bytes);
    }
    return drafts;
  }

  function seedSettingDrafts(list: AdminSetting[]): Record<string, string> {
    const drafts: Record<string, string> = {};
    for (const setting of list) drafts[setting.key] = String(setting.value);
    return drafts;
  }

  function seedCidDrafts(list: AdminCid[]): Record<string, string> {
    const drafts: Record<string, string> = {};
    for (const item of list) {
      drafts[item.cid] = item.quota_override_bytes === null ? '' : String(item.quota_override_bytes);
    }
    return drafts;
  }

  function settingLabel(key: string): string {
    return SETTING_LABELS[key] ?? key;
  }

  function signedBytes(value: number): string {
    if (value === 0) return '0 B';
    return `${value > 0 ? '+' : '−'}${formatBytes(Math.abs(value))}`;
  }

  onMount(() => {
    void loadAll();
  });

  async function loadAll(): Promise<void> {
    loading = true;
    error = null;
    try {
      const [userList, settingList, calibrationResponse] = await Promise.all([
        listAdminUsers(),
        getAdminSettings(),
        getAdminCalibration(),
      ]);
      users = userList.users;
      quotaDrafts = seedUserDrafts(users);
      settings = settingList.settings;
      settingDrafts = seedSettingDrafts(settings);
      calibration = calibrationResponse.calibration;
    } catch (cause) {
      error = describeError(cause);
    } finally {
      loading = false;
    }
  }

  async function reloadUsers(): Promise<void> {
    const response = await listAdminUsers();
    users = response.users;
    quotaDrafts = seedUserDrafts(users);
  }

  /// 统一管理按钮的 busy / 提示 / 错误：失败由 Dashboard 的 onError 翻译（401 会跳转）。
  async function act(key: string, action: () => Promise<string | null>): Promise<void> {
    if (busy !== null) return;
    busy = key;
    error = null;
    notice = null;
    try {
      const message = await action();
      if (message) notice = message;
    } catch (cause) {
      error = describeError(cause);
    } finally {
      busy = null;
    }
  }

  async function toggleAdmin(user: AdminUser): Promise<void> {
    const next = !user.is_admin;
    const prompt = next
      ? `将 ${user.email} 设为实例管理员？管理员可以管理整个实例的用户与配额。`
      : `取消 ${user.email} 的管理员身份？`;
    if (!window.confirm(prompt)) return;
    await act(`role:${user.user_id}`, async () => {
      await setAdminRole(user.user_id, next);
      await reloadUsers();
      // 角色可能变的是自己：让 Dashboard 重新拉取 /me，失去管理员身份时隐藏管理入口。
      await onChanged();
      return `已${next ? '将 ' + user.email + ' 设为管理员' : '取消 ' + user.email + ' 的管理员身份'}。`;
    });
  }

  async function saveUserQuota(user: AdminUser): Promise<void> {
    const parsed = parseQuotaInput(quotaDrafts[user.user_id] ?? '');
    if (parsed.error || parsed.value === null) {
      error = parsed.error ?? '配额必须是非负整数（字节）。';
      notice = null;
      return;
    }
    const limit = parsed.value;
    await act(`uquota:${user.user_id}`, async () => {
      await setUserQuota(user.user_id, limit);
      await reloadUsers();
      return `已把 ${user.email} 的用户总配额上限设为 ${formatBytes(limit)}（${limit} 字节）。`;
    });
  }

  async function clearUserQuota(user: AdminUser): Promise<void> {
    await act(`uclear:${user.user_id}`, async () => {
      await setUserQuota(user.user_id, null);
      await reloadUsers();
      return `${user.email} 已回落到实例默认用户配额。`;
    });
  }

  async function toggleCids(user: AdminUser): Promise<void> {
    if (busy !== null) return;
    if (cidOwnerId === user.user_id) {
      cidOwnerId = null;
      cids = [];
      cidDrafts = {};
      return;
    }
    error = null;
    notice = null;
    cidOwnerId = user.user_id;
    cids = [];
    cidDrafts = {};
    cidsLoading = true;
    try {
      const response = await listAdminUserCids(user.user_id);
      cids = response.cids;
      cidDrafts = seedCidDrafts(cids);
    } catch (cause) {
      error = describeError(cause);
      cidOwnerId = null;
    } finally {
      cidsLoading = false;
    }
  }

  async function reloadCids(user: AdminUser): Promise<void> {
    const response = await listAdminUserCids(user.user_id);
    cids = response.cids;
    cidDrafts = seedCidDrafts(cids);
  }

  async function saveCidQuota(user: AdminUser | null, item: AdminCid): Promise<void> {
    if (!user) return;
    const parsed = parseQuotaInput(cidDrafts[item.cid] ?? '');
    if (parsed.error || parsed.value === null) {
      error = parsed.error ?? '配额必须是非负整数（字节）。';
      notice = null;
      return;
    }
    const limit = parsed.value;
    await act(`cid:${user.user_id}:${item.cid}`, async () => {
      await setCidQuota(user.user_id, item.cid, limit);
      await reloadCids(user);
      return `已把 ${user.email} 的 cid「${item.cid}」配额上限设为 ${formatBytes(limit)}（${limit} 字节）。`;
    });
  }

  async function clearCidQuota(user: AdminUser | null, item: AdminCid): Promise<void> {
    if (!user) return;
    await act(`cidclear:${user.user_id}:${item.cid}`, async () => {
      await setCidQuota(user.user_id, item.cid, null);
      await reloadCids(user);
      return `cid「${item.cid}」已回落到实例默认 cid 配额。`;
    });
  }

  async function saveSetting(setting: AdminSetting): Promise<void> {
    const parsed = parseQuotaInput(settingDrafts[setting.key] ?? '');
    if (parsed.error || parsed.value === null) {
      error = parsed.error ?? '参数值必须是正整数。';
      notice = null;
      return;
    }
    if (parsed.value <= 0) {
      error = '参数值必须是正整数。';
      notice = null;
      return;
    }
    const value = parsed.value;
    await act(`setting:${setting.key}`, async () => {
      const response = await updateAdminSettings({ [setting.key]: value });
      settings = response.settings;
      settingDrafts = seedSettingDrafts(settings);
      return `已保存实例参数「${settingLabel(setting.key)}」：${formatBytes(value)}（${value} 字节）。`;
    });
  }

  async function clearSetting(setting: AdminSetting): Promise<void> {
    await act(`settingclear:${setting.key}`, async () => {
      const response = await updateAdminSettings({ [setting.key]: null });
      settings = response.settings;
      settingDrafts = seedSettingDrafts(settings);
      return `实例参数「${settingLabel(setting.key)}」已恢复为配置文件默认值。`;
    });
  }

  async function calibrate(): Promise<void> {
    if (busy !== null) return;
    if (
      !window.confirm(
        '从数据库实际存储字节重新统计所有用户的用量？这会全量扫描数据面，数据量大时可能较慢；未回收的数据也计入。',
      )
    ) {
      return;
    }
    await act('calibrate', async () => {
      const report = await runAdminCalibration();
      calibration = report;
      return `校准完成：当前总字节 ${formatBytes(report.total_bytes)}，相对旧读数 ${signedBytes(report.drift_bytes)}。`;
    });
  }
</script>

{#if loading}
  <section class="panel-card">
    <p class="muted">正在加载实例管理…</p>
  </section>
{:else}
  <div class="panel-stack">
    {#if error}
      <p class="message message--error" role="alert">{error}</p>
    {/if}
    {#if notice}
      <p class="message message--success" role="status">{notice}</p>
    {/if}

    <p class="hint">
      实例管理仅供管理员使用：可调整其他用户的角色与配额、设置整个实例的运行时参数，并手动触发用量校准。
      账号页只能管理自己的 cid 与凭证；本页操作影响整个实例。
    </p>

    <section class="panel-card">
      <div class="panel-card__head">
        <h2>用户与配额</h2>
        <span class="muted">{users.length} 位用户</span>
      </div>
      <p class="hint">
        管理员身份来自控制面数据库中的管理员位：首个注册用户自动成为管理员，此后由管理员在下方授予或取消。
        个人配额为空时使用实例默认值；保存后立即生效，无需重启。最后一个管理员不能降级。
      </p>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>用户</th>
              <th>角色</th>
              <th>已用量</th>
              <th>生效配额</th>
              <th>个人总配额覆盖（字节）</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {#each users as user (user.user_id)}
              <tr>
                <td>
                  <div>{user.email}</div>
                  <div class="muted mono" title={user.user_id}>{shortId(user.user_id, 12)}</div>
                </td>
                <td>
                  {#if user.is_admin}
                    <span class="badge badge--granted">管理员</span>
                  {:else}
                    <span class="badge">普通用户</span>
                  {/if}
                </td>
                <td>
                  {formatBytes(user.used_bytes)}
                  <div class="muted mono">{user.used_bytes} B</div>
                </td>
                <td>
                  {formatBytes(user.quota_bytes)}
                  <div class="muted">
                    {user.quota_override_bytes === null
                      ? `默认 ${formatBytes(user.default_quota_bytes)}`
                      : '个人覆盖'}
                  </div>
                </td>
                <td>
                  <input
                    type="number"
                    min="0"
                    step="1"
                    inputmode="numeric"
                    placeholder={`默认 ${user.default_quota_bytes}`}
                    aria-label={`${user.email} 的个人总配额上限（字节）`}
                    bind:value={quotaDrafts[user.user_id]}
                  />
                  <div class="admin-actions">
                    <button
                      class="button--primary button--small"
                      type="button"
                      disabled={busy !== null}
                      onclick={() => saveUserQuota(user)}
                    >
                      {busy === `uquota:${user.user_id}` ? '保存中…' : '保存'}
                    </button>
                    <button
                      class="button--ghost button--small"
                      type="button"
                      disabled={busy !== null || user.quota_override_bytes === null}
                      onclick={() => clearUserQuota(user)}
                    >
                      恢复默认
                    </button>
                  </div>
                </td>
                <td>
                  <div class="admin-actions">
                    <button
                      class="button--ghost button--small"
                      type="button"
                      disabled={busy !== null}
                      onclick={() => toggleAdmin(user)}
                    >
                      {busy === `role:${user.user_id}`
                        ? '处理中…'
                        : user.is_admin
                          ? '取消管理员'
                          : '设为管理员'}
                    </button>
                    <button
                      class="button--small"
                      type="button"
                      disabled={busy !== null}
                      onclick={() => toggleCids(user)}
                    >
                      {cidOwnerId === user.user_id ? '收起 cid' : '管理 cid 配额'}
                    </button>
                  </div>
                </td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
    </section>

    {#if cidOwner}
      <section class="panel-card">
        <div class="panel-card__head">
          <h2>cid 级配额 · {cidOwner.email}</h2>
          <span class="muted">{cids.length} 个 cid</span>
        </div>
        <p class="hint">
          cid 配额与用户总配额同时生效：任一上限用尽，数据面都会以 507 拒绝写入。这里只列出该用户已创建的空间。
        </p>
        {#if cidsLoading}
          <p class="muted">正在加载 cid…</p>
        {:else if cids.length === 0}
          <p class="muted">该用户还没有创建任何 cid。</p>
        {:else}
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>cid</th>
                  <th>已用量</th>
                  <th>生效配额</th>
                  <th>cid 配额覆盖（字节）</th>
                </tr>
              </thead>
              <tbody>
                {#each cids as item (item.cid)}
                  <tr>
                    <td class="mono">{item.cid}</td>
                    <td>
                      {formatBytes(item.used_bytes)}
                      <div class="muted mono">{item.used_bytes} B</div>
                    </td>
                    <td>
                      {formatBytes(item.quota_bytes)}
                      <div class="muted">
                        {item.quota_override_bytes === null
                          ? `默认 ${formatBytes(item.default_quota_bytes)}`
                          : '个人覆盖'}
                      </div>
                    </td>
                    <td>
                      <input
                        type="number"
                        min="0"
                        step="1"
                        inputmode="numeric"
                        placeholder={`默认 ${item.default_quota_bytes}`}
                        aria-label={`cid ${item.cid} 的配额上限（字节）`}
                        bind:value={cidDrafts[item.cid]}
                      />
                      <div class="admin-actions">
                        <button
                          class="button--primary button--small"
                          type="button"
                          disabled={busy !== null}
                          onclick={() => saveCidQuota(cidOwner, item)}
                        >
                          保存
                        </button>
                        <button
                          class="button--ghost button--small"
                          type="button"
                          disabled={busy !== null || item.quota_override_bytes === null}
                          onclick={() => clearCidQuota(cidOwner, item)}
                        >
                          恢复默认
                        </button>
                      </div>
                    </td>
                  </tr>
                {/each}
              </tbody>
            </table>
          </div>
        {/if}
      </section>
    {/if}

    <section class="panel-card">
      <div class="panel-card__head">
        <h2>实例运行时参数</h2>
        <span class="muted">保存后覆盖配置文件</span>
      </div>
      <p class="hint">
        这三项配额上限原本只在 yaml 中配置。管理员保存覆盖后以控制面数据库为准，并在每次配额判定时即时读取；
        「恢复默认」会删除覆盖、回到配置文件的值。策略与客户端轮询间隔不在此处配置。
      </p>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>参数</th>
              <th>当前生效</th>
              <th>配置默认</th>
              <th>覆盖值（字节）</th>
            </tr>
          </thead>
          <tbody>
            {#each settings as setting (setting.key)}
              <tr>
                <td>
                  <div>{settingLabel(setting.key)}</div>
                  <div class="muted mono">{setting.key}</div>
                  <span class={setting.overridden ? 'badge badge--implied' : 'badge'}>
                    {setting.overridden ? '已覆盖' : '使用默认'}
                  </span>
                </td>
                <td>
                  {formatBytes(setting.value)}
                  <div class="muted mono">{setting.value} B</div>
                </td>
                <td>
                  {formatBytes(setting.default_value)}
                  <div class="muted mono">{setting.default_value} B</div>
                </td>
                <td>
                  <input
                    type="number"
                    min="1"
                    step="1"
                    inputmode="numeric"
                    placeholder={`默认 ${setting.default_value}`}
                    aria-label={`${settingLabel(setting.key)} 的覆盖值（字节）`}
                    bind:value={settingDrafts[setting.key]}
                  />
                  <div class="admin-actions">
                    <button
                      class="button--primary button--small"
                      type="button"
                      disabled={busy !== null}
                      onclick={() => saveSetting(setting)}
                    >
                      {busy === `setting:${setting.key}` ? '保存中…' : '保存'}
                    </button>
                    <button
                      class="button--ghost button--small"
                      type="button"
                      disabled={busy !== null || !setting.overridden}
                      onclick={() => clearSetting(setting)}
                    >
                      恢复默认
                    </button>
                  </div>
                </td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
    </section>

    <section class="panel-card">
      <div class="panel-card__head">
        <h2>用量校准</h2>
        <button
          class="button--primary button--small"
          type="button"
          disabled={busy !== null}
          onclick={calibrate}
        >
          {busy === 'calibrate' ? '校准中…' : '从数据库重算用量'}
        </button>
      </div>
      <p class="hint">
        手动从控制面与数据面的真实数据库内容重新统计：以 slot_version 的实际存储字节为准，包含已删除但尚未被
        GC 回收的数据。校准结果会显示在下方并保存为最近一次校准；只有 GC 收敛后数字才精确，在此之前它是真实占用的上界。
      </p>

      {#if calibration === null}
        <p class="muted">尚未执行过校准。点击右上角按钮手动触发一次全量重算。</p>
      {:else}
        <div class="admin-summary">
          <div>
            <span class="muted">校准时间</span>
            <div>{formatDateTime(calibration.created_at)}</div>
          </div>
          <div>
            <span class="muted">发起人</span>
            <div class="mono" title={calibration.requested_by}>{shortId(calibration.requested_by, 12)}</div>
          </div>
          <div>
            <span class="muted">校准总字节</span>
            <div>{formatBytes(calibration.total_bytes)}</div>
          </div>
          <div>
            <span class="muted">旧读数</span>
            <div>{formatBytes(calibration.previous_total_bytes)}</div>
          </div>
          <div>
            <span class="muted">偏差</span>
            <div>{signedBytes(calibration.drift_bytes)}</div>
          </div>
          <div>
            <span class="muted">未归属用户的字节</span>
            <div>{formatBytes(calibration.orphan_bytes)}</div>
          </div>
        </div>
        <p class="message message--success">{calibration.note}</p>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>用户</th>
                <th>校准用量</th>
                <th>旧读数</th>
                <th>偏差</th>
                <th>cid 明细</th>
              </tr>
            </thead>
            <tbody>
              {#each calibration.users as item (item.user_id)}
                <tr>
                  <td>
                    <div>{item.email}</div>
                    {#if item.is_admin}<span class="badge badge--granted">管理员</span>{/if}
                  </td>
                  <td>
                    {formatBytes(item.used_bytes)}
                    <div class="muted mono">{item.used_bytes} B</div>
                  </td>
                  <td>
                    {formatBytes(item.previous_used_bytes)}
                    <div class="muted mono">{item.previous_used_bytes} B</div>
                  </td>
                  <td>{signedBytes(item.drift_bytes)}</td>
                  <td>
                    {#if item.cids.length === 0}
                      <span class="muted">—</span>
                    {:else}
                      <ul class="admin-cid-list">
                        {#each item.cids as cid (cid.cid)}
                          <li>
                            <span class="mono">{cid.cid}</span>
                            <span class="muted">：{formatBytes(cid.bytes)}（{cid.bytes} B）</span>
                          </li>
                        {/each}
                      </ul>
                    {/if}
                  </td>
                </tr>
              {/each}
            </tbody>
          </table>
        </div>
      {/if}
    </section>
  </div>
{/if}

<style>
  .admin-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 8px;
  }

  .admin-actions button {
    white-space: nowrap;
  }

  .admin-summary {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 12px;
    margin: 14px 0;
  }

  .admin-cid-list {
    margin: 0;
    padding-left: 18px;
    white-space: normal;
  }

  td input[type='number'] {
    width: 12rem;
    max-width: 100%;
  }
</style>
