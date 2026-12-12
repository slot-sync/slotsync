<script>
  import { onMount } from 'svelte';
  import { cp, gatewayConfig, getAll } from './lib/gateway.js';
  import { loginWithPasskey as passkeyLogin, passkeysSupported, registerPasskey as passkeyRegister } from './lib/webauthn.js';
  import { createSlotSync } from './vendor/slotsyncjs/index.ts';
  const defaultPolicy = { v: 1, retention: { window: '1w', min_age: 14400000000, top: 5, rank: 'age', expire_checkpoint: false, rescan_reclaimed: false } };
  const seed = {
    spaces: [
      { id: 'notes', name: '个人笔记', policy: structuredClone(defaultPolicy) },
      { id: 'browser-settings', name: '浏览器设置', policy: { ...structuredClone(defaultPolicy), retention: { ...defaultPolicy.retention, window: '30d' } } },
      { id: 'agent-memory', name: '助手记忆', policy: structuredClone(defaultPolicy) }
    ],
    slots: [
      { name: 'theme', space: 'notes', value: 'dark', updated: new Date().toISOString() },
      { name: 'last-opened', space: 'notes', value: '2026-12-04T09:30:00Z', updated: new Date().toISOString() },
      { name: 'language', space: 'browser-settings', value: 'zh-CN', updated: new Date().toISOString() },
      { name: 'pinned-items', space: 'agent-memory', value: ['项目A', '项目B'], updated: new Date().toISOString() }
    ],
    devices: [
      { id: 'd1', name: '我的电脑', detail: 'Chrome · Windows', scopes: '读写全部空间', last: '刚刚', current: true },
      { id: 'd2', name: 'iPhone', detail: 'Safari · iOS', scopes: '读写个人笔记', last: '今天 08:42' },
      { id: 'd3', name: '工作笔记本', detail: 'Edge · Windows', scopes: '只读浏览器设置', last: '昨天' }
    ],
    sessions: [{ id: 's1', name: '当前浏览器', created: '今天', current: true }, { id: 's2', name: '家用电脑浏览器', created: '昨天' }],
    activity: [{ text: '更新了 theme', space: '个人笔记', at: new Date().toISOString() }]
  };
  function readData() {
    try { return { ...seed, ...JSON.parse(localStorage.getItem('slotsync-ui-data') || '{}') }; }
    catch { return seed; }
  }
  const initial = readData();
  let spaces = $state(initial.spaces);
  let slots = $state(initial.slots);
  let devices = $state(initial.devices);
  let sessions = $state(initial.sessions);
  let activity = $state(initial.activity);
  let usage = $state(null);
  let sdkClients = new Map();
  let loggedIn = $state(localStorage.getItem('slotsync-ui-login') === 'yes');
  let email = $state(localStorage.getItem('slotsync-ui-email') || 'demo@slotsync.local');
  let page = $state('home');
  let authMode = $state('login');
  let query = $state('');
  let notice = $state('');
  let loginEmail = $state(gatewayConfig.live ? '' : 'demo@slotsync.local');
  let loginPassword = $state('');
  let newSpaceName = $state('');
  let newSpaceId = $state('');
  let editingPolicyId = $state('');
  let policyDraft = $state('');
  let modal = $state('');
  let slotName = $state('');
  let slotSpace = $state('');
  let slotValue = $state('');
  let editingSlot = $state('');
  let editingSlotSpace = $state('');
  let selectedSpaces = $state(['notes']);
  let passwordCurrent = $state('');
  let passwordNext = $state('');
  let passwordAgain = $state('');
  let connectedCid = $state('');
  let oauthMode = $state(new URLSearchParams(window.location.search).get('oauth') || '');
  let oauthConsent = $state(null);
  let oauthError = $state('');
  let oauthPolicy = $state('');
  let oauthLoading = $state(false);
  const specialPaths = ['/forgot-password', '/reset-password', '/verify-email', '/verify-email-change'];
  let specialPath = $state(window.location.pathname);
  let specialState = $state('idle');
  let specialMessage = $state('');
  let forgotEmail = $state('');
  let resetPassword = $state('');
  let resetPasswordAgain = $state('');
  let totpCode = $state('');
  let authError = $state('');
  let authErrorCode = $state('');
  let pendingVerification = $state(false);
  let verificationNotice = $state('');
  let emailVerified = $state(true);
  let totpEnabled = $state(false);
  let totpEnrollment = $state(null);
  let totpInput = $state('');
  let passkeys = $state([]);
  let passkeyLabel = $state('');
  let passkeyBusy = $state(false);
  let emailChangeAddress = $state('');

  const pages = [
    { id: 'home', icon: '⌂', label: '总览' },
    { id: 'spaces', icon: '▦', label: '空间与数据' },
    { id: 'devices', icon: '▣', label: '设备与会话' },
    { id: 'account', icon: '⚙', label: '账号设置' },
    { id: 'authorize', icon: '♧', label: '应用授权' }
  ];
  let pageName = $derived(pages.find((item) => item.id === page)?.label ?? '总览');
  let filteredSlots = $derived(slots.filter((s) => `${s.name} ${spaceName(s.space)} ${JSON.stringify(s.value)}`.toLowerCase().includes(query.toLowerCase())));
  let dataBytes = $derived(slots.reduce((n, s) => n + new Blob([JSON.stringify(s.value)]).size, 0));
  let activityDays = $derived(Array.from({ length: 84 }, (_, i) => {
    const date = new Date(); date.setDate(date.getDate() - (83 - i));
    const count = activity.filter((a) => new Date(a.at).toDateString() === date.toDateString()).length;
    return { date: date.toLocaleDateString('zh-CN'), count };
  }));

  $effect(() => { if (page === 'account' && loggedIn && gatewayConfig.live) void loadPasskeys(); });

  onMount(async () => {
    if (specialPaths.includes(specialPath)) {
      if (specialPath === '/verify-email') await completeEmailVerification();
      else if (specialPath === '/verify-email-change') await completeEmailChange();
      return;
    }
    if (oauthMode === 'consent') await loadOAuthConsent();
    if (!gatewayConfig.live) return;
    try {
      const me = await cp('/account/me');
      email = me.email; loggedIn = true;
      emailVerified = me.email_verified !== false; totpEnabled = !!me.totp_enabled;
      if (oauthMode === 'login') { window.location.assign('/oauth2/resume'); return; }
      await refreshRemote();
    } catch (error) {
      if (error?.code === 'email_verification_required') { loggedIn = true; pendingVerification = true; }
      else loggedIn = false;
    }
  });

  function specialToken() { return new URLSearchParams(window.location.search).get('token') || ''; }

  async function completeEmailVerification() {
    const token = specialToken();
    if (!token) { specialState = 'failed'; specialMessage = '链接里没有验证令牌。'; return; }
    specialState = 'busy';
    try {
      await cp('/account/verify-email', { method: 'POST', body: { token } });
      specialState = 'done'; specialMessage = '邮箱验证成功，现在可以登录了。';
    } catch (error) { specialState = 'failed'; specialMessage = error.message || '验证失败，链接可能已过期。'; }
  }

  async function completeEmailChange() {
    const token = specialToken();
    if (!token) { specialState = 'failed'; specialMessage = '链接里没有验证令牌。'; return; }
    specialState = 'busy';
    try {
      await cp('/account/email-change/confirm', { method: 'POST', body: { token } });
      specialState = 'done'; specialMessage = '新邮箱已验证并生效。';
    } catch (error) { specialState = 'failed'; specialMessage = error.message || '更换邮箱失败，链接可能已过期。'; }
  }

  async function requestPasswordResetMail() {
    if (!forgotEmail.trim()) { flash('请输入注册邮箱'); return; }
    if (!gatewayConfig.live) { flash('本地演示模式不发送邮件'); return; }
    specialState = 'busy';
    try {
      await cp('/account/password-reset', { method: 'POST', body: { email: forgotEmail.trim() } });
      specialState = 'done';
      specialMessage = '如果该邮箱已经注册，重置链接已经发出，请查收邮件。';
    } catch (error) { specialState = 'failed'; specialMessage = error.message || '发送失败，请稍后再试。'; }
  }

  async function submitPasswordReset() {
    if (resetPassword.length < 8) { flash('新密码至少 8 位'); return; }
    if (resetPassword !== resetPasswordAgain) { flash('两次输入的新密码不一致'); return; }
    const token = specialToken();
    if (!token) { specialState = 'failed'; specialMessage = '链接里没有重置令牌。'; return; }
    specialState = 'busy';
    try {
      await cp('/account/password-reset/confirm', { method: 'POST', body: { token, new_password: resetPassword } });
      specialState = 'done'; specialMessage = '密码已重置，请用新密码登录。';
    } catch (error) { specialState = 'failed'; specialMessage = error.message || '重置失败，链接可能已过期。'; }
  }

  function authFailure(error) {
    authErrorCode = error?.code || '';
    if (authErrorCode === 'login_locked') authError = '失败次数过多，账号或来源 IP 已被临时锁定。请稍后再试；若已锁定，请联系管理员解锁。';
    else if (authErrorCode === 'totp_required') authError = '这个账号启用了两步验证，请输入认证器上的 6 位验证码。';
    else if (authErrorCode === 'too_many_requests') authError = '尝试次数过多，请稍后再试。';
    else authError = error?.message || '登录失败，请检查邮箱和密码。';
  }

  async function signInWithPasskey() {
    if (!gatewayConfig.live) { flash('本地演示模式不支持 passkey'); return; }
    if (!passkeysSupported()) { flash('当前浏览器不支持 passkey 登录'); return; }
    passkeyBusy = true; authError = ''; authErrorCode = '';
    try {
      await passkeyLogin(cp, loginEmail.trim());
      email = loginEmail.trim(); loggedIn = true; emailVerified = true; pendingVerification = false;
      if (oauthMode === 'login') { window.location.assign('/oauth2/resume'); return; }
      await refreshRemote(); flash('已用 passkey 登录');
    } catch (error) { authFailure(error); }
    finally { passkeyBusy = false; }
  }

  async function addPasskey() {
    if (!passkeysSupported()) { flash('当前浏览器不支持 passkey'); return; }
    passkeyBusy = true;
    try {
      const created = await passkeyRegister(cp, passkeyLabel.trim());
      passkeyLabel = ''; await loadPasskeys(); flash(`已添加 passkey：${created?.label || 'passkey'}`);
    } catch (error) { flash(error.message || '添加 passkey 失败'); }
    finally { passkeyBusy = false; }
  }

  async function loadPasskeys() {
    try { passkeys = await cp('/account/passkeys'); } catch { passkeys = []; }
  }

  async function removePasskey(credentialId) {
    if (!confirm('删除这枚 passkey？删除后只能用密码登录。')) return;
    try { await cp(`/account/passkeys/${encodeURIComponent(credentialId)}`, { method: 'DELETE' }); await loadPasskeys(); flash('已删除 passkey'); }
    catch (error) { flash(error.message); }
  }

  async function resendVerification() {
    try { await cp('/account/verify-email/resend', { method: 'POST', body: { email } }); verificationNotice = '验证邮件已重新发送，请查收。'; }
    catch (error) { verificationNotice = error.message || '发送失败，请稍后再试。'; }
  }

  async function enrollTotp() {
    try { totpEnrollment = await cp('/account/totp/enroll', { method: 'POST' }); totpInput = ''; flash('把密钥加入认证器后输入验证码激活'); }
    catch (error) { flash(error.message); }
  }

  async function activateTotp() {
    if (!/^\d{6}$/.test(totpInput.trim())) { flash('请输入 6 位验证码'); return; }
    try {
      await cp('/account/totp/activate', { method: 'POST', body: { code: totpInput.trim() } });
      totpEnabled = true; totpEnrollment = null; totpInput = ''; flash('两步验证已启用');
    } catch (error) { flash(error.message); }
  }

  async function disableTotp() {
    const password = prompt('请输入当前密码以关闭两步验证：');
    if (!password) return;
    try { await cp('/account/totp/disable', { method: 'POST', body: { password } }); totpEnabled = false; flash('两步验证已关闭'); }
    catch (error) { flash(error.message); }
  }

  async function requestEmailChange() {
    if (!emailChangeAddress.trim()) { flash('请输入新邮箱'); return; }
    try {
      await cp('/account/email-change', { method: 'POST', body: { new_email: emailChangeAddress.trim() } });
      emailChangeAddress = ''; flash('验证邮件已发送到新邮箱，验证后才会生效');
    } catch (error) { flash(error.message); }
  }

  async function loadOAuthConsent() {
    const params = new URLSearchParams(window.location.search);
    oauthLoading = true; oauthError = '';
    try {
      const response = await fetch(`/oauth2/consent/data?${new URLSearchParams({ client_id: params.get('client_id') || '', state: params.get('state') || '' })}`, { credentials: 'include', cache: 'no-store' });
      const data = await response.json();
      if (!response.ok) throw new Error(data.message || '无法读取授权请求');
      oauthConsent = data; oauthPolicy = data.policy || JSON.stringify(defaultPolicy, null, 2);
    } catch (error) { oauthError = error.message || '授权信息加载失败'; }
    finally { oauthLoading = false; }
  }

  function scopeGranted(scope) { return oauthConsent?.previouslyGrantedScopes?.includes(scope) || false; }
  function requested(scope) { return oauthConsent?.requestedScopes?.includes(scope) || false; }
  function cidList() { return [...new Set((oauthConsent?.requestedScopes || []).map((s) => s.split(':')[1]))]; }

  function sdkFor(cid) {
    if (!sdkClients.has(cid)) sdkClients.set(cid, createSlotSync({
      gatewayUrl: gatewayConfig.origin,
      clientId: gatewayConfig.clientId,
      redirectUri: gatewayConfig.redirectUri,
      cid,
      policy: defaultPolicy,
      pollInterval: 30000
    }));
    return sdkClients.get(cid);
  }
  async function refreshRemote() {
    const [clients, remoteUsage, tokens, remoteSessions] = await Promise.all([
      getAll('/clients', 'clients'), cp('/usage'), getAll('/tokens', 'tokens'), getAll('/sessions', 'sessions')
    ]);
    usage = remoteUsage;
    devices = tokens.map((t) => ({ id: t.id, name: t.label || `设备 ${t.id.slice(0, 8)}`, detail: (t.scopes || []).join(', '), scopes: (t.scopes || []).join(', '), last: t.last_used_at || '尚未使用', current: false }));
    sessions = remoteSessions.map((s) => ({ id: s.id, name: s.user_agent || '网页登录会话', created: s.created_at, current: false }));
    spaces = await Promise.all(clients.map(async (c) => {
      let policy = structuredClone(defaultPolicy);
      try { policy = await cp(`/clients/${encodeURIComponent(c.cid)}/policy`); } catch {}
      return { id: c.cid, name: c.cid, policy, slot_count: c.slot_count, total_bytes: c.total_bytes };
    }));
    const merged = [];
    for (const space of spaces) {
      const client = sdkFor(space.id);
      if (client.auth.status !== 'authenticated') continue;
      const count = await client.list();
      const list = count.total ? await client.list({ start: 0, end: count.total }) : count;
      for (const meta of list.slots) {
        let value = '';
        try { const bytes = await client.get(meta.sid); value = bytes ? new TextDecoder().decode(bytes) : ''; try { value = JSON.parse(value); } catch {} } catch {}
        merged.push({ name: meta.sid, space: space.id, value, updated: meta.updated_at });
      }
    }
    slots = merged;
  }
  async function connectCid(cid) {
    connectedCid = cid;
    const client = sdkFor(cid);
    if (client.auth.status !== 'authenticated') { await client.auth.login(); return; }
    await refreshRemote(); flash(`已连接空间 ${cid}`);
  }
  function requireSdk(cid) {
    const client = sdkFor(cid);
    if (client.auth.status !== 'authenticated') { void client.auth.login(); return null; }
    return client;
  }

  function persist() {
    localStorage.setItem('slotsync-ui-data', JSON.stringify({ spaces, slots, devices, sessions, activity }));
  }
  function flash(message) { notice = message; setTimeout(() => notice = '', 2600); }
  function spaceName(id) { return spaces.find((s) => s.id === id)?.name || id; }
  function addActivity(text, space = '') {
    activity.unshift({ text, space: space || '工作区', at: new Date().toISOString() });
    activity = activity.slice(0, 300); persist();
  }
  async function enterDemo() {
    if (!loginEmail.trim()) { flash('请输入邮箱'); return; }
    if (gatewayConfig.live) {
      authError = ''; authErrorCode = '';
      try {
        let registered = null;
        if (authMode === 'register') {
          registered = await cp('/account/register', { method: 'POST', body: { email: loginEmail.trim(), password: loginPassword } });
        }
        const session = await cp('/account/login', {
          method: 'POST',
          body: { email: loginEmail.trim(), password: loginPassword, totp_code: totpCode.trim() || undefined }
        });
        email = session?.email || loginEmail.trim(); loggedIn = true;
        emailVerified = session?.email_verified !== false;
        pendingVerification = emailVerified === false;
        if (registered?.email_verified === false) verificationNotice = '注册成功，请先查收验证邮件完成验证。';
        if (oauthMode === 'login') { window.location.assign('/oauth2/resume'); return; }
        if (pendingVerification) { flash('登录成功，但需要先验证邮箱'); return; }
        await loadAccountProfile(); await refreshRemote(); flash('登录成功');
      } catch (error) { authFailure(error); }
      return;
    }
    email = loginEmail.trim(); loggedIn = true;
    localStorage.setItem('slotsync-ui-login', 'yes'); localStorage.setItem('slotsync-ui-email', email);
    flash(authMode === 'register' ? '演示账号已创建' : '已进入本地演示');
  }

  async function loadAccountProfile() {
    try {
      const me = await cp('/account/me');
      email = me.email; emailVerified = me.email_verified !== false; totpEnabled = !!me.totp_enabled;
    } catch { /* 待验证状态下 /me 会被拒绝，保持登录页里的状态 */ }
  }
  async function logout() {
    if (gatewayConfig.live) { try { await cp('/account/logout', { method: 'POST' }); } catch {} }
    loggedIn = false; page = 'home'; pendingVerification = false; authError = ''; authErrorCode = ''; totpCode = ''; totpEnrollment = null;
    localStorage.removeItem('slotsync-ui-login');
  }
  async function addSpace() {
    const id = newSpaceId.trim().toLowerCase();
    if (!newSpaceName.trim() || !/^[a-z0-9][a-z0-9_-]*$/.test(id)) { flash('请填写名称，并用英文、数字、短横线或下划线作为标识'); return; }
    if (spaces.some((s) => s.id === id)) { flash('这个空间标识已经存在'); return; }
    if (gatewayConfig.live) {
      try { await cp('/clients', { method: 'POST', body: { cid: id, policy: defaultPolicy } }); await refreshRemote(); modal = ''; flash('空间已创建'); }
      catch (error) { flash(error.message); }
      return;
    }
    spaces.push({ id, name: newSpaceName.trim(), policy: structuredClone(defaultPolicy) });
    addActivity(`新建空间 ${newSpaceName.trim()}`, newSpaceName.trim()); newSpaceName = ''; newSpaceId = ''; flash('空间已添加');
  }
  async function removeSpace(s) {
    if (!confirm(`删除「${s.name}」及其中全部数据项？此操作无法撤销。`)) return;
    if (gatewayConfig.live) { try { await cp(`/clients/${encodeURIComponent(s.id)}`, { method: 'DELETE' }); await refreshRemote(); flash('空间已删除'); } catch (error) { flash(error.message); } return; }
    spaces = spaces.filter((x) => x.id !== s.id); slots = slots.filter((x) => x.space !== s.id);
    addActivity(`删除空间 ${s.name}`); flash('空间及其数据项已删除');
  }
  function startPolicy(s) { editingPolicyId = s.id; policyDraft = JSON.stringify(s.policy, null, 2); }
  async function savePolicy(s) {
    try {
      const policy = JSON.parse(policyDraft);
      if (!policy || Array.isArray(policy) || typeof policy !== 'object') throw Error();
      if (gatewayConfig.live) { await cp(`/clients/${encodeURIComponent(s.id)}/policy`, { method: 'PUT', body: policy }); await refreshRemote(); }
      else spaces = spaces.map((x) => x.id === s.id ? { ...x, policy } : x);
      addActivity(`更新空间规则 ${s.name}`, s.name); editingPolicyId = ''; flash('保留规则已保存');
    } catch { flash('规则需要是有效的 JSON 对象'); }
  }
  function startSlot(slot = null) {
    editingSlot = slot?.name || ''; slotName = slot?.name || '';
    editingSlotSpace = slot?.space || ''; slotSpace = slot?.space || spaces[0]?.id || ''; slotValue = JSON.stringify(slot?.value ?? '', null, 2); modal = 'slot';
  }
  async function saveSlot() {
    if (!slotName.trim() || !slotSpace) { flash('请填写名称并选择空间'); return; }
    let value;
    try { value = JSON.parse(slotValue); } catch { value = slotValue; }
    const old = editingSlot;
    if (old && !gatewayConfig.live) slots = slots.filter((s) => !(s.name === old && s.space === editingSlotSpace));
    if (!gatewayConfig.live && slots.some((s) => s.name === slotName.trim() && s.space === slotSpace)) { flash('该空间中已经有同名数据项'); return; }
    if (gatewayConfig.live) {
      const client = requireSdk(slotSpace); if (!client) return;
      try { await client.put(slotName.trim(), typeof value === 'string' ? value : JSON.stringify(value)); await refreshRemote(); modal = ''; flash('数据项已保存'); }
      catch (error) { flash(error.message); }
      return;
    }
    slots.unshift({ name: slotName.trim(), space: slotSpace, value, updated: new Date().toISOString() });
    addActivity(`${old ? '编辑' : '新增'}数据项 ${slotName.trim()}`, spaceName(slotSpace)); modal = ''; flash('数据项已保存');
  }
  async function removeSlot(slot) {
    if (!confirm(`删除数据项「${slot.name}」？`)) return;
    if (gatewayConfig.live) { const client = requireSdk(slot.space); if (!client) return; try { await client.delete(slot.name); await refreshRemote(); flash('数据项已删除'); } catch (error) { flash(error.message); } return; }
    slots = slots.filter((s) => s !== slot); addActivity(`删除数据项 ${slot.name}`, spaceName(slot.space)); flash('数据项已删除');
  }
  async function revokeDevice(device) {
    if (!confirm(`撤销「${device.name}」的设备授权？`)) return;
    if (gatewayConfig.live) { try { await cp(`/tokens/${encodeURIComponent(device.id)}`, { method: 'DELETE' }); await refreshRemote(); flash('设备授权已撤销'); } catch (error) { flash(error.message); } return; }
    devices = devices.filter((d) => d.id !== device.id); addActivity(`撤销设备 ${device.name}`); flash('设备授权已撤销');
  }
  async function revokeSession(session) {
    if (!confirm(`结束「${session.name}」的网页登录会话？`)) return;
    if (gatewayConfig.live) { try { await cp(`/sessions/${encodeURIComponent(session.id)}`, { method: 'DELETE' }); await refreshRemote(); flash('会话已结束'); } catch (error) { flash(error.message); } return; }
    sessions = sessions.filter((s) => s.id !== session.id); addActivity(`结束会话 ${session.name}`); flash('会话已结束');
  }
  async function savePassword() {
    if (!passwordCurrent || passwordNext.length < 8) { flash('请输入当前密码，并设置至少 8 位的新密码'); return; }
    if (passwordNext !== passwordAgain) { flash('两次输入的新密码不一致'); return; }
    if (gatewayConfig.live) { try { await cp('/account/password', { method: 'PUT', body: { old_password: passwordCurrent, new_password: passwordNext } }); await logout(); flash('密码已修改，请重新登录'); } catch (error) { flash(error.message); } return; }
    passwordCurrent = ''; passwordNext = ''; passwordAgain = ''; addActivity('修改了账号密码'); flash('本地演示密码已更新；真实密码需由服务端保存');
  }
  async function deleteAccount() {
    if (!confirm('删除本浏览器中的 SlotSync 演示资料？此操作无法撤销。')) return;
    if (gatewayConfig.live) { const password = prompt('请输入当前账号密码以确认注销：'); if (!password) return; try { await cp('/account', { method: 'DELETE', body: { password } }); await logout(); flash('账号已注销'); } catch (error) { flash(error.message); } return; }
    localStorage.removeItem('slotsync-ui-data'); localStorage.removeItem('slotsync-ui-login'); localStorage.removeItem('slotsync-ui-email');
    spaces = structuredClone(seed.spaces); slots = structuredClone(seed.slots); devices = structuredClone(seed.devices); sessions = structuredClone(seed.sessions); activity = structuredClone(seed.activity);
    loggedIn = false; page = 'home'; flash('本地演示资料已清除');
  }
  function authorize() { if (!selectedSpaces.length) { flash('至少选择一个空间'); return; } addActivity(`授权应用访问 ${selectedSpaces.length} 个空间`); flash('演示授权已记录在活动中'); }
</script>

{#if specialPaths.includes(specialPath)}
  <main class="auth-screen"><section class="auth-card">
    <div class="brand auth-brand"><span class="brand-mark">S</span><span>SlotSync</span></div>
    {#if specialPath === '/verify-email' || specialPath === '/verify-email-change'}
      <h1>{specialPath === '/verify-email' ? '验证邮箱' : '确认新邮箱'}</h1>
      {#if specialState === 'done'}
        <div class="notice">{specialMessage}</div>
        <button class="button primary full" onclick={() => window.location.assign('/login')}>去登录</button>
      {:else if specialState === 'failed'}
        <div class="notice">{specialMessage}</div>
        <button class="button full" onclick={() => window.location.assign('/login')}>返回登录</button>
      {:else}
        <p>{specialState === 'busy' ? '正在验证链接…' : '正在读取链接…'}</p>
      {/if}
    {:else if specialPath === '/forgot-password'}
      <h1>忘记密码</h1>
      {#if specialState === 'done'}
        <div class="notice">{specialMessage}</div>
        <button class="button full" onclick={() => window.location.assign('/login')}>返回登录</button>
      {:else if specialState === 'failed'}
        <div class="notice">{specialMessage}</div>
        <button class="button full" onclick={() => specialState = 'idle'}>重试</button>
      {:else}
        <p>输入注册邮箱，我们会发送一封带重置链接的邮件。</p>
        <label>邮箱<input type="email" bind:value={forgotEmail} placeholder="you@example.com" /></label>
        <button class="button primary full" onclick={requestPasswordResetMail} disabled={specialState === 'busy'}>发送重置邮件</button>
        <button class="text-button auth-switch" onclick={() => window.location.assign('/login')}>返回登录</button>
      {/if}
    {:else if specialPath === '/reset-password'}
      <h1>重置密码</h1>
      {#if specialState === 'done'}
        <div class="notice">{specialMessage}</div>
        <button class="button primary full" onclick={() => window.location.assign('/login')}>去登录</button>
      {:else if specialState === 'failed'}
        <div class="notice">{specialMessage}</div>
        <button class="button full" onclick={() => window.location.assign('/forgot-password')}>重新获取链接</button>
      {:else}
        <p>设置一个新的登录密码。</p>
        <label>新密码<input type="password" bind:value={resetPassword} placeholder="至少 8 位" /></label>
        <label>再次输入新密码<input type="password" bind:value={resetPasswordAgain} /></label>
        <button class="button primary full" onclick={submitPasswordReset} disabled={specialState === 'busy'}>保存新密码</button>
      {/if}
    {/if}
  </section></main>
{:else if oauthMode === 'consent'}
  <main class="auth-screen"><section class="auth-card consent-card"><div class="brand auth-brand"><span class="brand-mark">S</span><span>SlotSync</span></div><h1>授权确认</h1>
    {#if oauthLoading}<p>正在读取授权请求…</p>{:else if oauthError}<div class="notice">{oauthError}</div><button class="button" onclick={() => window.location.assign('/')}>返回登录</button>{:else if oauthConsent}
      <p><strong>{oauthConsent.clientName}</strong> 请求访问账号 <strong>{oauthConsent.username}</strong> 的数据。请核对权限后再继续。</p>
      <form method="post" action="/oauth2/consent">
        <input type="hidden" name="_csrf" value={oauthConsent.csrfToken || ''}/><input type="hidden" name="client_id" value={oauthConsent.clientId}/><input type="hidden" name="state" value={oauthConsent.state}/>
        {#each cidList() as cid}
          <section class="consent-cid"><h2>{cid}</h2>
            {#each ['read', 'write'] as permission}
              {@const scope = `client:${cid}:${permission}`}
              {#if requested(scope)}<label class="consent-scope"><input type="checkbox" name="scope" value={scope} checked={true} disabled={scopeGranted(scope)}/>{#if scopeGranted(scope)}<input type="hidden" name="scope" value={scope}/>{/if}<span>{permission === 'read' ? '读取数据' : '写入数据（包含读取）'}</span>{#if scopeGranted(scope)}<small>已授予</small>{/if}</label>{:else if permission === 'read' && requested(`client:${cid}:write`)}<label class="consent-scope muted"><input type="checkbox" checked disabled/><span>读取数据（写入权限包含读取）</span></label>{/if}
            {/each}
          </section>
        {/each}
        <label class="policy-label">新空间数据规则 JSON（仅创建尚不存在的空间时使用）<textarea class="code-input" name="policy" bind:value={oauthPolicy} spellcheck="false"></textarea></label>
        <div class="consent-actions"><button class="button" type="submit" name="cancel" value="1">拒绝</button><button class="button primary" type="submit">允许所选权限</button></div>
      </form>
      <div class="notice">授权后，应用可在所选空间中访问对应数据。只会提交本次请求的权限。</div>
    {/if}
  </section></main>
{:else if !loggedIn}
  <main class="auth-screen"><section class="auth-card"><div class="brand auth-brand"><span class="brand-mark">S</span><span>SlotSync</span></div><h1>{oauthMode === 'login' ? '登录后继续授权' : authMode === 'login' ? '欢迎回来' : '创建账号'}</h1><p>{oauthMode === 'login' ? '登录后会返回应用授权请求，请确认应用名称和访问权限。' : gatewayConfig.live ? '登录或注册 SlotSync 账号以管理同步数据。' : '当前为本地演示模式，不会连接真实账号服务。'}</p>
    {#if authMode === 'register' && !gatewayConfig.live}<label>昵称<input placeholder="怎么称呼你" /></label>{/if}
    <label>邮箱<input type="email" bind:value={loginEmail} placeholder="you@example.com" /></label><label>密码<input type="password" bind:value={loginPassword} placeholder={gatewayConfig.live ? '请输入账号密码（注册至少 8 位）' : '任意密码即可进入演示'} /></label>
    {#if authMode === 'login' && authErrorCode === 'totp_required'}<label>两步验证码<input inputmode="numeric" autocomplete="one-time-code" maxlength="6" bind:value={totpCode} placeholder="认证器上的 6 位数字" /></label>{/if}
    {#if authError}<div class="notice" role="alert">{authError}</div>{/if}
    <button class="button primary full" onclick={enterDemo}>{oauthMode === 'login' ? (authMode === 'login' ? '登录并继续' : '注册并继续') : authMode === 'login' ? (gatewayConfig.live ? '登录' : '进入演示') : (gatewayConfig.live ? '创建账号' : '创建并进入')}</button>
    {#if gatewayConfig.live && authMode === 'login'}
      <button class="button full" onclick={signInWithPasskey} disabled={passkeyBusy}>{passkeyBusy ? '等待认证器…' : '用 passkey 登录'}</button>
      <button class="text-button auth-switch" onclick={() => window.location.assign('/forgot-password')}>忘记密码？</button>
    {/if}
    <button class="text-button auth-switch" onclick={() => authMode = authMode === 'login' ? 'register' : 'login'}>{authMode === 'login' ? (gatewayConfig.live ? '没有账号？注册' : '没有账号？创建演示账号') : '已有账号？返回登录'}</button>
    {#if !gatewayConfig.live}<div class="notice">提醒：此演示不会验证或安全保存密码。正式登录需连接项目后端。</div>{/if}
  </section></main>
{:else}
<div class="app-shell">
  <aside class="sidebar"><a class="brand" href="#top" onclick={(e) => { e.preventDefault(); page = 'home'; }}><span class="brand-mark">S</span><span>SlotSync</span></a><p class="nav-caption">工作区</p><nav aria-label="主导航">{#each pages as item}<button class:active={page === item.id} class="nav-item" onclick={() => page = item.id}><span class="nav-icon">{item.icon}</span>{item.label}</button>{/each}</nav><button class="profile" onclick={() => page = 'account'}><span class="avatar">{email.slice(0, 1).toUpperCase()}</span><span>{email}<small>本地演示账号</small></span></button></aside>
  <main id="top"><header class="topbar"><span class="mobile-brand">SlotSync</span><span class="breadcrumb">工作区 / {pageName}</span><span class="status">● 本地演示 <button class="text-button" onclick={logout}>退出</button></span></header>
    <div class="content">
      {#if gatewayConfig.live}<div class="notice">已启用本地后端模式 · {gatewayConfig.origin} · OAuth 客户端：{gatewayConfig.clientId}</div>{/if}
      {#if page === 'home'}
        <div class="heading"><div><h1>总览</h1><p>你好，{email}。数据保存在当前浏览器。</p></div><button class="button primary" onclick={() => page = 'spaces'}>查看空间 →</button></div>
        <section class="stats"><article class="card"><span>同步空间</span><strong>{spaces.length}</strong><small>{gatewayConfig.live ? '服务端空间' : '本地空间'}</small></article><article class="card"><span>数据项</span><strong>{slots.length}</strong><small>已连接空间的数据项</small></article><article class="card"><span>存储用量</span><strong>{gatewayConfig.live && usage ? (usage.used_bytes / 1048576).toFixed(1) : (dataBytes / 1024).toFixed(1)} <small>{gatewayConfig.live && usage ? 'MB' : 'KB'}</small></strong><small>{gatewayConfig.live && usage ? `上限 ${(usage.quota_bytes / 1048576).toFixed(0)} MB` : '演示估算'}</small></article><article class="card"><span>{gatewayConfig.live ? 'OAuth 凭证' : '已授权设备'}</span><strong>{devices.length}</strong><small>网页登录会话 {sessions.length} 个</small></article></section>
        <div class="two-col"><section class="panel"><div class="panel-title"><h2>空间用量</h2><span>演示上限 100 MB</span></div>{#each spaces as s}<div class="usage-label"><span>{s.name}</span><span>{slots.filter((x) => x.space === s.id).length} 项</span></div><div class="progress"><i style={`width:${Math.min(100, Math.max(5, slots.filter((x) => x.space === s.id).length * 8))}%`}></i></div>{/each}<button class="button" onclick={() => page = 'spaces'}>管理空间</button></section><section class="panel"><div class="panel-title"><h2>最近活动</h2><span>最近 5 条</span></div>{#each activity.slice(0, 5) as a}<div class="activity"><i></i><div>{a.text}<small>{a.space} · {new Date(a.at).toLocaleString('zh-CN')}</small></div></div>{:else}<p>还没有活动记录</p>{/each}</section></div>
        <section class="panel"><div class="panel-title"><h2>同步活动</h2><span>最近 12 周</span></div><div class="heatmap">{#each activityDays as day}<span class:level1={day.count > 0} class:level2={day.count > 1} class:level3={day.count > 3} title={`${day.date}：${day.count} 次活动`}></span>{/each}</div><div class="heat-legend">少 <i></i><i></i><i></i><i></i> 多</div></section>
      {:else if page === 'spaces'}
        <div class="heading"><div><h1>空间与数据</h1><p>创建空间、设置保留规则，并管理数据项。</p></div><button class="button primary" onclick={() => modal = 'space'}>＋ 新建空间</button></div><div class="notice">本地演示：变更会保存在此浏览器。接入服务端后才会跨设备同步。</div>
        {#if modal === 'space'}<section class="panel new-space"><h2>新建空间</h2><label>空间名称<input bind:value={newSpaceName} placeholder="例如：我的笔记" /></label><label>空间标识<input bind:value={newSpaceId} placeholder="例如：my-notes" /></label><button class="button primary" onclick={addSpace}>创建</button><button class="button" onclick={() => modal = ''}>取消</button></section>{/if}
        <section class="panel"><div class="panel-title"><h2>我的空间 <span class="badge">{spaces.length} 个</span></h2></div><div class="table-scroll"><table><thead><tr><th>名称</th><th>标识</th><th>数据项</th><th>保留规则</th><th>操作</th></tr></thead><tbody>{#each spaces as s}<tr><td><b>▦ {s.name}</b></td><td><code>{s.id}</code></td><td>{slots.filter((x) => x.space === s.id).length || s.slot_count || 0}</td><td>{s.policy?.retention?.window ? `窗口 ${s.policy.retention.window}` : '默认规则'}</td><td><button class="text-button" onclick={() => { query = s.name; }}>筛选</button>{#if gatewayConfig.live}<button class="text-button" onclick={() => connectCid(s.id)}>{connectedCid === s.id ? '刷新数据' : '授权读取'}</button>{/if}<button class="text-button" onclick={() => startPolicy(s)}>规则</button><button class="text-button red" onclick={() => removeSpace(s)}>删除</button></td></tr>{/each}</tbody></table></div></section>
        {#if editingPolicyId}<section class="panel form-panel"><div class="panel-title"><h2>编辑「{spaceName(editingPolicyId)}」保留规则</h2></div><p>按 JSON 对象填写完整规则。</p><textarea class="code-input" bind:value={policyDraft}></textarea><button class="button primary" onclick={() => savePolicy(spaces.find((s) => s.id === editingPolicyId))}>保存规则</button> <button class="button" onclick={() => editingPolicyId = ''}>取消</button></section>{/if}
        <section class="panel"><div class="panel-title"><h2>数据项</h2><button class="button primary" onclick={() => startSlot()}>＋ 新建数据项</button></div><input class="search" bind:value={query} placeholder="搜索名称、空间或内容…"/><div class="table-scroll"><table><thead><tr><th>名称</th><th>空间</th><th>当前值</th><th>最近更新</th><th>操作</th></tr></thead><tbody>{#each filteredSlots as s}<tr><td><code>{s.name}</code></td><td>{spaceName(s.space)}</td><td><code class="truncate">{JSON.stringify(s.value)}</code></td><td>{new Date(s.updated).toLocaleString('zh-CN')}</td><td><button class="text-button" onclick={() => startSlot(s)}>编辑</button><button class="text-button red" onclick={() => removeSlot(s)}>删除</button></td></tr>{:else}<tr><td colspan="5" class="empty">没有匹配的数据项</td></tr>{/each}</tbody></table></div></section>
      {:else if page === 'devices'}
        <div class="heading"><div><h1>设备与会话</h1><p>分别管理应用设备授权和网页登录会话。</p></div></div><div class="notice">撤销仅在当前浏览器演示数据中生效；真实凭证需要后端支持。</div>
        <section class="panel"><div class="panel-title"><h2>已授权设备</h2><span>{devices.length} 台</span></div><div class="table-scroll"><table><thead><tr><th>设备</th><th>授权范围</th><th>最近使用</th><th>操作</th></tr></thead><tbody>{#each devices as d}<tr><td><b>{d.name}</b><small>{d.detail}</small></td><td>{d.scopes}</td><td>{d.last}</td><td>{#if d.current}<span class="badge">当前设备</span>{:else}<button class="text-button red" onclick={() => revokeDevice(d)}>撤销</button>{/if}</td></tr>{:else}<tr><td colspan="4" class="empty">没有已授权设备</td></tr>{/each}</tbody></table></div></section>
        <section class="panel"><div class="panel-title"><h2>网页登录会话</h2><span>{sessions.length} 个</span></div><div class="table-scroll"><table><thead><tr><th>会话</th><th>登录时间</th><th>操作</th></tr></thead><tbody>{#each sessions as s}<tr><td>{s.name}{#if s.current} <span class="badge">当前</span>{/if}</td><td>{s.created}</td><td>{#if s.current}—{:else}<button class="text-button red" onclick={() => revokeSession(s)}>结束会话</button>{/if}</td></tr>{:else}<tr><td colspan="3" class="empty">没有其他会话</td></tr>{/each}</tbody></table></div></section>
      {:else if page === 'authorize'}
        <div class="heading"><div><h1>应用授权</h1><p>选择允许访问的空间和权限。</p></div></div><section class="panel form-panel"><div class="panel-title"><h2>SlotSync Demo App</h2><span class="badge">本地演示</span></div><p>该应用请求访问以下空间：</p><div class="space-checks">{#each spaces as s}<label><span><input type="checkbox" checked={selectedSpaces.includes(s.id)} onchange={(e) => selectedSpaces = e.currentTarget.checked ? [...selectedSpaces, s.id] : selectedSpaces.filter((id) => id !== s.id)}/>{s.name}</span><small>读取和写入</small></label>{/each}</div><div class="notice">本地确认不会签发真实 token；服务端 OAuth 接口准备好后再完成真正授权。</div><button class="button" onclick={() => flash('已取消授权')}>取消</button> <button class="button primary" onclick={authorize}>确认授权</button></section>
      {:else}
        <div class="heading"><div><h1>账号设置</h1><p>{email}{emailVerified ? '' : ' · 邮箱待验证'}</p></div></div>
        {#if !emailVerified}<section class="panel form-panel"><h2>邮箱验证</h2><p>邮箱通过验证后，这个账号才能使用同步等其余功能。</p><button class="button" onclick={resendVerification}>重新发送验证邮件</button>{#if verificationNotice}<div class="notice">{verificationNotice}</div>{/if}</section>{/if}
        <section class="panel form-panel"><h2>两步验证（TOTP）</h2>
          <p>启用后登录需要额外输入认证器上的 6 位验证码；认证器丢失时仍可用密码登录并重新设置。</p>
          {#if totpEnabled}
            <div class="notice">两步验证已启用。</div><button class="button danger" onclick={disableTotp}>关闭两步验证</button>
          {:else if totpEnrollment}
            <p>密钥：<code>{totpEnrollment.secret}</code></p>
            <p>或手动添加 URI：<code class="truncate">{totpEnrollment.otpauth_uri}</code></p>
            <label>认证器给出的 6 位验证码<input inputmode="numeric" maxlength="6" bind:value={totpInput} /></label>
            <button class="button primary" onclick={activateTotp}>激活两步验证</button>
            <button class="button" onclick={() => totpEnrollment = null}>取消</button>
          {:else}
            <button class="button primary" onclick={enrollTotp}>开始设置</button>
          {/if}
        </section>
        <section class="panel form-panel"><h2>passkey（免密码登录）</h2>
          <p>登记一枚 passkey 后可用系统认证器（Windows Hello、指纹等）直接登录，无需输入密码。passkey 是密码的替代方式，不是额外的一重验证。</p>
          <label>名称<input bind:value={passkeyLabel} placeholder="例如：我的笔记本" /></label>
          <button class="button primary" onclick={addPasskey} disabled={passkeyBusy}>{passkeyBusy ? '等待认证器…' : '添加 passkey'}</button>
          {#if passkeys.length}<div class="table-scroll"><table><thead><tr><th>名称</th><th>登记时间</th><th>操作</th></tr></thead><tbody>{#each passkeys as p}<tr><td>{p.label}</td><td>{new Date(p.created_at).toLocaleString('zh-CN')}</td><td><button class="text-button red" onclick={() => removePasskey(p.credential_id)}>删除</button></td></tr>{/each}</tbody></table></div>{:else}<p class="muted">还没有登记 passkey。</p>{/if}
        </section>
        <section class="panel form-panel"><h2>更换邮箱</h2>
          <p>新邮箱会收到一封验证邮件，验证通过后才会生效。</p>
          <label>新邮箱<input type="email" bind:value={emailChangeAddress} placeholder="new@example.com" /></label>
          <button class="button primary" onclick={requestEmailChange}>发送验证邮件</button>
        </section><section class="panel form-panel"><h2>修改密码</h2><div class="notice">此处只校验表单并记入本地活动；真实密码需要服务端保存。</div><label>当前密码<input type="password" bind:value={passwordCurrent}/></label><label>新密码<input type="password" bind:value={passwordNext}/></label><label>再次输入新密码<input type="password" bind:value={passwordAgain}/></label><button class="button primary" onclick={savePassword}>保存新密码</button></section><section class="panel form-panel"><h2>账号与本地数据</h2><p>清除当前浏览器保存的演示数据和登录状态。</p><button class="button danger" onclick={deleteAccount}>清除演示账号数据</button></section>
      {/if}
      <footer>SlotSync · 本地演示版 · 数据保存在当前浏览器</footer>
    </div>
  </main>
</div>
{/if}
{#if modal === 'slot'}<div class="modal-backdrop"><section class="modal"><h2>{editingSlot ? '编辑数据项' : '新建数据项'}</h2><label>名称<input bind:value={slotName} placeholder="例如：theme" /></label><label>所属空间<select bind:value={slotSpace}>{#each spaces as s}<option value={s.id}>{s.name}</option>{/each}</select></label><label>数据值（文本或 JSON）<textarea class="code-input" bind:value={slotValue}></textarea></label><div class="modal-actions"><button class="button" onclick={() => modal = ''}>取消</button><button class="button primary" onclick={saveSlot}>保存</button></div></section></div>{/if}
{#if pendingVerification}
<div class="modal-backdrop"><section class="modal">
  <h2>请先验证邮箱</h2>
  <p>验证链接已发送到 <strong>{email}</strong>。完成验证前，同步等资源请求会被拒绝；登录、注册与注销账号不受影响。</p>
  {#if verificationNotice}<div class="notice">{verificationNotice}</div>{/if}
  <div class="modal-actions"><button class="button" onclick={resendVerification}>重新发送</button><button class="button primary" onclick={() => pendingVerification = false}>稍后再说</button></div>
</section></div>
{/if}
{#if notice}<div class="toast" role="status">{notice}</div>{/if}
