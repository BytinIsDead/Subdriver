(() => {
  'use strict';

  const TOKEN_KEY = 'subdriver.admin.token';
  const TIER_INFO = {
    EVERYONE: 'Blocks restricted and mature-category content, Shorts, and livestreams.',
    TEEN_13: 'Blocks restricted and mature-category content. Shorts and livestreams are allowed.',
    MATURE_16: 'Blocks age-restricted content. Mature categories, Shorts, and livestreams are allowed.',
    UNRESTRICTED_18: 'No built-in age blocks. Keyword and channel blocklists still apply.',
  };
  const TYPE_LABEL = { ADMIN: 'Admin', MEMBER: 'Member', STANDARD: 'Standard', KID: 'Kid' };

  const state = {
    token: localStorage.getItem(TOKEN_KEY) || '',
    me: null,
    status: null,
    overview: null,
    instances: [],
    accounts: [],
    tab: 'overview',
  };

  const $ = (id) => document.getElementById(id);

  class ApiError extends Error {
    constructor(message, code, status) {
      super(message);
      this.name = 'ApiError';
      this.code = code;
      this.status = status;
      this.handled = false;
    }
  }

  // ---------------------------------------------------------------------------
  // DOM helpers
  // ---------------------------------------------------------------------------

  function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs)) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') node.className = value;
      else if (key === 'text') node.textContent = value;
      else if (key === 'dataset') Object.assign(node.dataset, value);
      else if (key.startsWith('on') && typeof value === 'function') node.addEventListener(key.slice(2).toLowerCase(), value);
      else if (value === true) node.setAttribute(key, '');
      else node.setAttribute(key, String(value));
    }
    appendChildren(node, children);
    return node;
  }

  function appendChildren(node, children) {
    for (const child of children.flat(Infinity)) {
      if (child === null || child === undefined || child === false) continue;
      node.append(child instanceof Node ? child : document.createTextNode(String(child)));
    }
  }

  function toast(message, tone = 'info') {
    const region = $('toasts');
    const node = el('div', { class: `toast ${tone}`, role: tone === 'error' ? 'alert' : 'status' }, message);
    region.append(node);
    const lifetime = tone === 'error' ? 6500 : 4200;
    window.setTimeout(() => {
      node.classList.add('leaving');
      window.setTimeout(() => node.remove(), 220);
    }, lifetime);
  }

  function notifyError(error) {
    if (error && error.handled) return;
    toast(error && error.message ? error.message : 'Something went wrong.', 'error');
  }

  function setButtonBusy(button, busy, busyLabel) {
    if (!button) return;
    if (busy) {
      if (!button.dataset.originalLabel) button.dataset.originalLabel = button.textContent;
      button.disabled = true;
      button.textContent = busyLabel || button.dataset.originalLabel;
    } else {
      button.disabled = false;
      if (button.dataset.originalLabel) {
        button.textContent = button.dataset.originalLabel;
        delete button.dataset.originalLabel;
      }
    }
  }

  function plural(count, one, many) {
    return count === 1 ? one : many;
  }

  function formatDate(value) {
    if (!value) return 'Never';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return date.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
  }

  function setView(view) {
    $('boot-view').hidden = view !== 'boot';
    $('auth-view').hidden = view !== 'auth';
    $('app-view').hidden = view !== 'app';
  }

  function closeDialog(id) {
    const dialog = $(id);
    if (dialog && dialog.open) dialog.close();
  }

  function closeAllDialogs() {
    document.querySelectorAll('dialog[open]').forEach((dialog) => dialog.close());
  }

  // ---------------------------------------------------------------------------
  // API and session
  // ---------------------------------------------------------------------------

  async function api(path, options = {}) {
    const headers = { Accept: 'application/json', ...(options.headers || {}) };
    if (options.body !== undefined) headers['Content-Type'] = 'application/json';
    if (options.auth !== false && state.token) headers.Authorization = `Bearer ${state.token}`;

    let response;
    try {
      response = await fetch(path, {
        method: options.method || 'GET',
        headers,
        body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
      });
    } catch (cause) {
      throw new ApiError('Cannot reach the Subdriver server.', 'NETWORK_ERROR', 0);
    }

    if (response.status === 204) return null;

    let payload = null;
    const text = await response.text();
    if (text) {
      try { payload = JSON.parse(text); } catch (cause) { payload = null; }
    }

    if (!response.ok) {
      const message = (payload && (payload.message || payload.error)) || `Request failed (${response.status}).`;
      const error = new ApiError(message, payload && payload.error, response.status);
      if (response.status === 401 && options.auth !== false && !options.skipSessionExpiry) {
        handleSessionExpired(error);
      }
      throw error;
    }
    return payload;
  }

  function clearSession() {
    state.token = '';
    localStorage.removeItem(TOKEN_KEY);
    state.me = null;
    state.overview = null;
    state.instances = [];
    state.accounts = [];
    state.tab = 'overview';
  }

  function handleSessionExpired(error) {
    if (error) error.handled = true;
    clearSession();
    closeAllDialogs();
    showAuth('login');
          toast('Session expired. Sign in again.', 'error');
  }

  function showAuth(mode) {
    setView('auth');
    const setup = mode === 'setup';
    $('setup-form').hidden = !setup;
    $('login-form').hidden = setup;
    $('auth-subtitle').textContent = setup
      ? 'Create the first account. It becomes the administrator.'
      : 'Sign in with an administrator account.';
    const target = setup ? $('setup-username') : $('login-username');
    window.setTimeout(() => target.focus(), 30);
  }

  async function enterApp() {
    closeAllDialogs();
    setView('app');
    $('current-user').textContent = state.me && state.me.account ? state.me.account.username : '';
    switchTab(state.tab || 'overview');
    await refreshData();
  }

  async function refreshData() {
    try {
      const [overview, instances, accountPayload] = await Promise.all([
        api('/subdriver/api/admin/overview'),
        api('/subdriver/api/admin/instances'),
        api('/subdriver/api/admin/accounts'),
      ]);
      state.overview = overview;
      state.instances = Array.isArray(instances) ? instances : [];
      state.accounts = accountPayload && Array.isArray(accountPayload.accounts) ? accountPayload.accounts : [];
      renderOverview();
      renderInstances();
      renderHousehold();
    } catch (error) {
      notifyError(error);
    }
  }

  // ---------------------------------------------------------------------------
  // Rendering: overview
  // ---------------------------------------------------------------------------

  function renderOverview() {
    const overview = state.overview;
    if (!overview) return;
    const alert = $('overview-alert');
    alert.replaceChildren();
    alert.className = 'notice';

    if (overview.instanceCount === 0) {
      alert.hidden = false;
      alert.append(
        el('span', {}, 'No upstream instance is configured. Passthrough returns 503 until you add one.'),
        el('button', { class: 'btn small', type: 'button', onclick: () => { switchTab('instances'); openInstanceDialog(); } }, 'Add instance')
      );
    } else if (overview.enabledInstanceCount === 0) {
      alert.hidden = false;
      alert.classList.add('bad');
      alert.append(
        el('span', {}, 'All upstream instances are disabled. Passthrough returns 503 until one is enabled.'),
        el('button', { class: 'btn small', type: 'button', onclick: () => switchTab('instances') }, 'Open instances')
      );
    } else if (overview.instancesUp === 0 && overview.instancesDown > 0) {
      alert.hidden = false;
      alert.append(
        el('span', {}, 'No instance passed the last health check. Requests still try every enabled instance in priority order.'),
        el('button', { class: 'btn small', type: 'button', onclick: () => switchTab('instances') }, 'Open instances')
      );
    } else {
      alert.hidden = true;
    }

    const upTone = overview.instancesUp > 0 ? 'ok' : (overview.instanceCount > 0 ? 'bad' : 'warn');
    const stats = [
      {
        label: 'Household accounts',
        value: overview.accountCount,
        hint: `${overview.profileCount} ${plural(overview.profileCount, 'profile', 'profiles')}`,
        tone: '',
      },
      {
        label: 'Upstream instances',
        value: `${overview.enabledInstanceCount} / ${overview.instanceCount}`,
        hint: 'enabled / total',
        tone: '',
      },
      {
        label: 'Instances up',
        value: overview.instancesUp,
        hint: overview.instanceCount === 0
          ? 'No instances configured'
          : `${overview.instancesDown} down · ${overview.instancesUnknown} unchecked`,
        tone: upTone,
      },
      {
        label: 'Server version',
        value: overview.version,
        hint: `Signed in as ${overview.adminUsername}`,
        tone: '',
      },
    ];

    const grid = $('stat-grid');
    grid.replaceChildren(...stats.map((stat) => el('article', { class: `stat-card ${stat.tone ? `tone-${stat.tone}` : ''}` },
      el('p', { class: 'stat-label' }, stat.label),
      el('p', { class: 'stat-value' }, stat.value),
      el('p', { class: 'stat-hint' }, stat.hint)
    )));
  }

  // ---------------------------------------------------------------------------
  // Rendering: upstream instances
  // ---------------------------------------------------------------------------

  function emptyBlock(title, message, buttonLabel, onClick) {
    return el('div', { class: 'empty' },
      el('strong', {}, title),
      el('p', {}, message),
      buttonLabel ? el('button', { class: 'btn primary', type: 'button', onclick: onClick }, buttonLabel) : null
    );
  }

  function tableBox(className, headers, rows) {
    return el('div', { class: 'table-box' },
      el('table', { class: `data-table ${className}` },
        el('thead', {}, el('tr', {}, headers.map((header) => el('th', { scope: 'col' }, header)))),
        el('tbody', {}, rows)
      )
    );
  }

  function renderInstances() {
    const list = $('instance-list');
    list.replaceChildren();
    if (state.instances.length === 0) {
      list.append(emptyBlock(
        'No instances',
        'Add the base URL of a Piped API instance. Subdriver sends requests there and retries the next instance on 5xx, 429, or connection errors.',
        'Add instance',
        () => openInstanceDialog()
      ));
      return;
    }

    const rows = state.instances.map((instance) => {
      const healthClass = instance.healthStatus === 'UP' ? 'up' : (instance.healthStatus === 'DOWN' ? 'down' : 'unknown');
      const toggle = el('input', {
        type: 'checkbox',
        'aria-label': `Enable ${instance.name}`,
        ...(instance.enabled ? { checked: true } : {}),
      });
      toggle.addEventListener('change', async () => {
        toggle.disabled = true;
        try {
          await api(`/subdriver/api/admin/instances/${instance.id}`, { method: 'PATCH', body: { enabled: toggle.checked } });
          toast(toggle.checked ? 'Instance enabled.' : 'Instance disabled.', 'success');
          await refreshData();
        } catch (error) {
          toggle.checked = !toggle.checked;
          toggle.disabled = false;
          notifyError(error);
        }
      });

      const checkBtn = el('button', { class: 'btn small', type: 'button' }, 'Check');
      checkBtn.addEventListener('click', async () => {
        setButtonBusy(checkBtn, true, 'Checking…');
        try {
          const updated = await api(`/subdriver/api/admin/instances/${instance.id}/check`, { method: 'POST' });
          if (updated.healthStatus === 'UP') toast(`${updated.name} is reachable (${updated.lastLatencyMs ?? 0} ms).`, 'success');
          else toast(`${updated.name} check failed: ${updated.lastError || 'no response'}`, 'error');
          await refreshData();
        } catch (error) {
          notifyError(error);
          setButtonBusy(checkBtn, false);
        }
      });

      const editBtn = el('button', { class: 'btn small', type: 'button', onclick: () => openInstanceDialog(instance) }, 'Edit');
      const deleteBtn = el('button', { class: 'btn small danger', type: 'button' }, 'Delete');
      deleteBtn.addEventListener('click', async () => {
        if (!window.confirm(`Delete instance "${instance.name}"?`)) return;
        setButtonBusy(deleteBtn, true, 'Deleting…');
        try {
          await api(`/subdriver/api/admin/instances/${instance.id}`, { method: 'DELETE' });
          toast('Instance deleted.', 'success');
          await refreshData();
        } catch (error) {
          notifyError(error);
          setButtonBusy(deleteBtn, false);
        }
      });

      const latency = instance.lastLatencyMs === null || instance.lastLatencyMs === undefined ? '' : `${instance.lastLatencyMs} ms`;
      return el('tr', {},
        el('td', {}, el('div', { class: 'cell-title' }, instance.name)),
        el('td', {}, el('span', { class: 'mono' }, instance.baseUrl)),
        el('td', { class: 'num' }, instance.priority),
        el('td', {},
          el('span', { class: `status ${healthClass}` }, instance.healthStatus),
          latency ? el('div', { class: 'cell-sub' }, latency) : null,
          instance.lastError ? el('div', { class: 'cell-sub error' }, instance.lastError) : null
        ),
        el('td', { class: 'num' }, formatDate(instance.lastCheckedAt)),
        el('td', {}, toggle),
        el('td', {}, el('div', { class: 'row-actions' }, checkBtn, editBtn, deleteBtn))
      );
    });

    list.append(tableBox('instances', ['Name', 'Base URL', 'Priority', 'Health', 'Last check', 'Enabled', 'Actions'], rows));
  }

  function openInstanceDialog(instance = null) {
    $('instance-dialog-title').textContent = instance ? 'Edit instance' : 'Add instance';
    $('instance-id').value = instance ? String(instance.id) : '';
    $('instance-name').value = instance ? instance.name : '';
    $('instance-url').value = instance ? instance.baseUrl : '';
    $('instance-priority').value = instance ? String(instance.priority) : '100';
    $('instance-enabled').checked = instance ? instance.enabled : true;
    $('instance-save').textContent = instance ? 'Save changes' : 'Add instance';
    $('instance-dialog').showModal();
    window.setTimeout(() => $('instance-name').focus(), 30);
  }

  async function submitInstanceForm(event) {
    event.preventDefault();
    const saveButton = $('instance-save');
    if (saveButton.disabled) return;

    const id = $('instance-id').value;
    const name = $('instance-name').value.trim();
    const baseUrl = $('instance-url').value.trim();
    const priorityRaw = $('instance-priority').value.trim();
    const priority = priorityRaw === '' ? null : Number(priorityRaw);

    if (!name) { toast('Enter a name for this instance.', 'error'); return; }
    if (!baseUrl) { toast('Enter the Piped API base URL.', 'error'); return; }
    if (priority !== null && (!Number.isInteger(priority) || priority < 0 || priority > 10000)) {
      toast('Priority must be a whole number from 0 to 10000.', 'error');
      return;
    }

    const payload = { name, baseUrl, enabled: $('instance-enabled').checked };
    if (priority !== null) payload.priority = priority;

    setButtonBusy(saveButton, true, id ? 'Saving…' : 'Adding…');
    try {
      if (id) await api(`/subdriver/api/admin/instances/${id}`, { method: 'PATCH', body: payload });
      else await api('/subdriver/api/admin/instances', { method: 'POST', body: payload });
      closeDialog('instance-dialog');
      toast(id ? 'Instance updated.' : 'Instance added.', 'success');
      await refreshData();
    } catch (error) {
      notifyError(error);
    } finally {
      setButtonBusy(saveButton, false);
    }
  }

  // ---------------------------------------------------------------------------
  // Rendering: household
  // ---------------------------------------------------------------------------

  function renderHousehold() {
    renderAccounts();
    renderProfiles();
  }

  function renderAccounts() {
    const list = $('account-list');
    list.replaceChildren();
    if (state.accounts.length === 0) {
      list.append(emptyBlock('No accounts', 'Create one with the form.'));
      return;
    }
    const rows = state.accounts.map((account) => {
      const count = Array.isArray(account.profiles) ? account.profiles.length : 0;
      return el('tr', {},
        el('td', {}, el('span', { class: 'cell-title' }, account.username)),
        el('td', {}, TYPE_LABEL[account.role] || account.role),
        el('td', { class: 'num' }, count),
        el('td', {}, formatDate(account.createdAt))
      );
    });
    list.append(tableBox('accounts', ['Username', 'Role', 'Profiles', 'Created'], rows));
  }

  function renderProfiles() {
    const grid = $('profile-grid');
    grid.replaceChildren();
    const profiles = state.accounts.flatMap((account) =>
      (account.profiles || []).map((profile) => ({ ...profile, accountUsername: profile.accountUsername || account.username }))
    );

    if (profiles.length === 0) {
      grid.append(emptyBlock(
        'No profiles',
        'Create a profile for each viewer. Backflow signs in with an account, then opens the profile with its PIN.',
        'New profile',
        () => openProfileDialog()
      ));
      return;
    }

    const rows = profiles.map((profile) => {
      const qol = profile.qol || {};
      const cleanup = [];
      if (qol.hideShorts) cleanup.push('Hide Shorts');
      if (qol.hideLivestreams) cleanup.push('Hide livestreams');
      if (qol.hideWatched) cleanup.push('Hide watched');

      const access = [
        profile.pinProtected ? 'PIN' : 'No PIN',
        profile.hasUpstreamToken ? 'Piped token' : 'Local only',
      ];

      const keywords = profile.blockedKeywords || [];
      const channels = profile.blockedChannels || [];
      const rules = [];
      if (keywords.length) {
        const shown = keywords.slice(0, 2).join(', ');
        rules.push(el('div', { class: 'rule-text', title: keywords.join('\n') }, `Keywords: ${shown}${keywords.length > 2 ? ` +${keywords.length - 2}` : ''}`));
      }
      if (channels.length) {
        const shown = channels.slice(0, 2).join(', ');
        rules.push(el('div', { class: 'rule-text', title: channels.join('\n') }, `Channels: ${shown}${channels.length > 2 ? ` +${channels.length - 2}` : ''}`));
      }

      const editBtn = el('button', { class: 'btn small', type: 'button', onclick: () => openProfileDialog(profile) }, 'Edit');
      const deleteBtn = el('button', { class: 'btn small danger', type: 'button' }, 'Delete');
      deleteBtn.addEventListener('click', async () => {
        if (!window.confirm(`Delete profile "${profile.name}"? Saved progress, rules, and tokens for this profile are removed.`)) return;
        setButtonBusy(deleteBtn, true, 'Deleting…');
        try {
          await api(`/subdriver/api/profiles/${profile.id}`, { method: 'DELETE' });
          toast('Profile deleted.', 'success');
          await refreshData();
        } catch (error) {
          notifyError(error);
          setButtonBusy(deleteBtn, false);
        }
      });

      return el('tr', {},
        el('td', {}, el('div', { class: 'cell-title' }, profile.name)),
        el('td', {},
          el('div', {}, profile.accountUsername),
          el('div', { class: 'cell-sub' }, `${TYPE_LABEL[profile.profileType] || profile.profileType} profile`)
        ),
        el('td', {}, el('span', { class: 'tier' }, profile.ageTier)),
        el('td', {}, el('div', { class: 'flags' }, access.join(' · '))),
        el('td', {}, el('div', { class: cleanup.length ? 'flags' : 'flags empty' }, cleanup.length ? cleanup.join(' · ') : 'None')),
        el('td', {}, rules.length ? el('div', {}, rules) : el('div', { class: 'flags empty' }, 'None')),
        el('td', {}, el('div', { class: 'row-actions' }, editBtn, deleteBtn))
      );
    });

    grid.append(tableBox('profiles', ['Profile', 'Account', 'Tier', 'Access', 'Feed cleanup', 'Blocklists', 'Actions'], rows));
  }

  async function submitAccountForm(event) {
    event.preventDefault();
    const form = $('account-form');
    const button = form.querySelector('button[type="submit"]');
    if (button.disabled) return;

    const username = $('account-username').value.trim();
    const password = $('account-password').value;
    const role = $('account-role').value;

    if (!username) { toast('Enter a username.', 'error'); return; }
    if (password.length < 8) { toast('Password must be at least 8 characters.', 'error'); return; }

    setButtonBusy(button, true, 'Creating…');
    try {
      const account = await api('/subdriver/api/admin/accounts', { method: 'POST', body: { username, password, role } });
      form.reset();
      toast('Account created.', 'success');
      await refreshData();
    } catch (error) {
      notifyError(error);
    } finally {
      setButtonBusy(button, false);
    }
  }

  function updateTierHint() {
    $('profile-tier-hint').textContent = TIER_INFO[$('profile-tier').value] || '';
  }

  function openProfileDialog(profile = null, presetAccountId = null) {
    if (state.accounts.length === 0) {
      toast('Create an account before adding a profile.', 'error');
      return;
    }

    const editing = Boolean(profile);
    const select = $('profile-account');
    select.replaceChildren();
    for (const account of state.accounts) {
      select.append(el('option', { value: String(account.id) }, `${account.username} (${account.role})`));
    }

    $('profile-dialog-title').textContent = editing ? 'Edit profile' : 'New profile';
    $('profile-save').textContent = editing ? 'Save changes' : 'Create profile';
    $('profile-id').value = editing ? String(profile.id) : '';

    if (editing) {
      select.value = String(profile.accountId);
      select.disabled = true;
      $('profile-account-hint').textContent = 'The profile stays with this account.';
    } else {
      select.disabled = false;
      const firstAccount = state.accounts[0];
      select.value = String(presetAccountId || firstAccount.id);
      $('profile-account-hint').textContent = 'The profile belongs to this account.';
    }

    $('profile-name').value = editing ? profile.name : '';
    $('profile-type').value = editing ? profile.profileType : 'STANDARD';
    $('profile-tier').value = editing ? profile.ageTier : 'EVERYONE';
    updateTierHint();

    const clearPin = $('profile-clear-pin');
    const clearToken = $('profile-clear-token');
    const pinInput = $('profile-pin');
    const tokenInput = $('profile-token');

    clearPin.checked = false;
    clearToken.checked = false;
    pinInput.disabled = false;
    tokenInput.disabled = false;
    pinInput.value = '';
    tokenInput.value = '';

    $('profile-clear-pin-wrap').hidden = !editing || !profile.pinProtected;
    pinInput.placeholder = editing && profile.pinProtected ? 'Leave blank to keep the current PIN' : '4 to 8 digits';
    $('profile-pin-hint').textContent = editing && profile.pinProtected
      ? 'Enter a new PIN to replace the current one, or tick "Remove current PIN".'
      : '4 to 8 digits. Leave blank for no PIN.';

    $('profile-clear-token-wrap').hidden = !editing || !profile.hasUpstreamToken;
    tokenInput.placeholder = editing && profile.hasUpstreamToken
      ? 'A token is already linked. Leave blank to keep it.'
      : 'Paste a Piped account token';
    $('profile-token-hint').textContent = editing && profile.hasUpstreamToken
      ? 'The linked token is never shown. Enter a new one to replace it, or tick "Use local-only mode".'
      : 'Leave blank for local-only mode. The token is stored in the database and sent only to your upstream Piped instance.';

    const qol = (editing && profile.qol) || { hideShorts: false, hideLivestreams: false, hideWatched: false };
    $('qol-shorts').checked = Boolean(qol.hideShorts);
    $('qol-livestreams').checked = Boolean(qol.hideLivestreams);
    $('qol-watched').checked = Boolean(qol.hideWatched);

    $('profile-keywords').value = editing ? (profile.blockedKeywords || []).join('\n') : '';
    $('profile-channels').value = editing ? (profile.blockedChannels || []).join('\n') : '';

    $('profile-dialog').showModal();
    window.setTimeout(() => $('profile-name').focus(), 30);
  }

  function splitLines(value) {
    return value.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);
  }

  async function submitProfileForm(event) {
    event.preventDefault();
    const saveButton = $('profile-save');
    if (saveButton.disabled) return;

    const id = $('profile-id').value;
    const editing = Boolean(id);
    const name = $('profile-name').value.trim();
    const profileType = $('profile-type').value;
    const ageTier = $('profile-tier').value;
    const pin = $('profile-pin').value.trim();
    const clearPin = $('profile-clear-pin').checked;
    const token = $('profile-token').value.trim();
    const clearToken = $('profile-clear-token').checked;

    if (!name) { toast('Enter a profile name.', 'error'); return; }
    if (!editing && state.accounts.length === 0) { toast('Create a household account first.', 'error'); return; }
    if (pin && !/^\d{4,8}$/.test(pin)) { toast('PIN must be 4 to 8 digits.', 'error'); return; }

    const payload = {
      name,
      profileType,
      ageTier,
      qol: {
        hideShorts: $('qol-shorts').checked,
        hideLivestreams: $('qol-livestreams').checked,
        hideWatched: $('qol-watched').checked,
      },
      blockedKeywords: splitLines($('profile-keywords').value),
      blockedChannels: splitLines($('profile-channels').value),
    };

    if (editing) {
      if (clearPin) payload.pin = '';
      else if (pin) payload.pin = pin;
      if (clearToken) payload.upstreamToken = '';
      else if (token) payload.upstreamToken = token;
    } else {
      payload.accountId = Number($('profile-account').value);
      if (pin) payload.pin = pin;
      if (token) payload.upstreamToken = token;
    }

    setButtonBusy(saveButton, true, editing ? 'Saving…' : 'Creating…');
    try {
      if (editing) await api(`/subdriver/api/profiles/${id}`, { method: 'PATCH', body: payload });
      else await api('/subdriver/api/profiles', { method: 'POST', body: payload });
      closeDialog('profile-dialog');
      toast(editing ? 'Profile saved.' : 'Profile created.', 'success');
      await refreshData();
    } catch (error) {
      notifyError(error);
    } finally {
      setButtonBusy(saveButton, false);
    }
  }

  // ---------------------------------------------------------------------------
  // Tabs, auth forms, and event wiring
  // ---------------------------------------------------------------------------

  function switchTab(tab) {
    const target = document.querySelector(`.tab[data-tab="${tab}"]`) ? tab : 'overview';
    state.tab = target;
    document.querySelectorAll('.tab').forEach((button) => {
      const active = button.dataset.tab === target;
      button.classList.toggle('active', active);
      button.setAttribute('aria-selected', active ? 'true' : 'false');
    });
    document.querySelectorAll('.tab-panel').forEach((panel) => {
      panel.hidden = panel.dataset.panel !== target;
    });
  }

  async function submitSetupForm(event) {
    event.preventDefault();
    const form = $('setup-form');
    const button = form.querySelector('button[type="submit"]');
    if (button.disabled) return;

    const username = $('setup-username').value.trim();
    const password = $('setup-password').value;
    const confirm = $('setup-confirm').value;

    if (!username) { toast('Enter an admin username.', 'error'); return; }
    if (password.length < 8) { toast('Password must be at least 8 characters.', 'error'); return; }
    if (password !== confirm) { toast('The passwords do not match.', 'error'); return; }

    setButtonBusy(button, true, 'Creating account…');
    try {
      await api('/subdriver/api/auth/register', { method: 'POST', body: { username, password }, auth: false });
      const login = await api('/subdriver/api/auth/login', { method: 'POST', body: { username, password }, auth: false });
      state.token = login.token;
      localStorage.setItem(TOKEN_KEY, login.token);
      state.me = { account: login.account, profile: login.profile, tokenScope: 'ACCOUNT', expiresAt: login.expiresAt };
      form.reset();
      toast('Admin account created.', 'success');
      await enterApp();
    } catch (error) {
      notifyError(error);
    } finally {
      setButtonBusy(button, false);
    }
  }

  async function submitLoginForm(event) {
    event.preventDefault();
    const form = $('login-form');
    const button = form.querySelector('button[type="submit"]');
    if (button.disabled) return;

    const username = $('login-username').value.trim();
    const password = $('login-password').value;
    if (!username || !password) { toast('Enter your username and password.', 'error'); return; }

    setButtonBusy(button, true, 'Signing in…');
    try {
      const login = await api('/subdriver/api/auth/login', { method: 'POST', body: { username, password }, auth: false });
      if (!login.account || login.account.role !== 'ADMIN' || login.profile) {
        toast('This page needs an admin account. Member accounts use Backflow.', 'error');
        return;
      }
      state.token = login.token;
      localStorage.setItem(TOKEN_KEY, login.token);
      state.me = { account: login.account, profile: null, tokenScope: 'ACCOUNT', expiresAt: login.expiresAt };
      $('login-password').value = '';
      toast(`Signed in as ${login.account.username}.`, 'success');
      await enterApp();
    } catch (error) {
      notifyError(error);
    } finally {
      setButtonBusy(button, false);
    }
  }

  async function signOut() {
    const button = $('logout-btn');
    setButtonBusy(button, true, 'Signing out…');
    try {
      if (state.token) {
        await api('/subdriver/api/auth/logout', { method: 'POST', skipSessionExpiry: true });
      }
    } catch (error) {
      // Local sign-out still clears the browser session.
    } finally {
      clearSession();
      closeAllDialogs();
      showAuth('login');
      toast('Signed out.', 'info');
      setButtonBusy(button, false);
    }
  }

  function wireEvents() {
    document.querySelectorAll('.tab').forEach((button) => {
      button.addEventListener('click', () => switchTab(button.dataset.tab));
    });

    $('setup-form').addEventListener('submit', submitSetupForm);
    $('login-form').addEventListener('submit', submitLoginForm);
    $('logout-btn').addEventListener('click', signOut);
    $('account-form').addEventListener('submit', submitAccountForm);
    $('instance-form').addEventListener('submit', submitInstanceForm);
    $('profile-form').addEventListener('submit', submitProfileForm);

    $('refresh-btn').addEventListener('click', async () => {
      const button = $('refresh-btn');
      setButtonBusy(button, true, 'Refreshing…');
      try {
        await refreshData();
        toast('Dashboard refreshed.', 'info');
      } finally {
        setButtonBusy(button, false);
      }
    });

    $('add-instance-btn').addEventListener('click', () => openInstanceDialog());
    $('add-profile-btn').addEventListener('click', () => openProfileDialog());

    $('check-all-btn').addEventListener('click', async () => {
      const button = $('check-all-btn');
      if (state.instances.length === 0) { toast('Add an upstream instance first.', 'info'); return; }
      setButtonBusy(button, true, 'Checking…');
      try {
        const payload = await api('/subdriver/api/admin/instances/check', { method: 'POST' });
        const checked = payload && Array.isArray(payload.instances) ? payload.instances : [];
        const up = checked.filter((instance) => instance.healthStatus === 'UP').length;
        toast(`${up} of ${checked.length} ${plural(checked.length, 'instance', 'instances')} reachable.`, up === checked.length ? 'success' : 'error');
        await refreshData();
      } catch (error) {
        notifyError(error);
      } finally {
        setButtonBusy(button, false);
      }
    });

    document.querySelectorAll('[data-close-dialog]').forEach((button) => {
      button.addEventListener('click', () => closeDialog(button.dataset.closeDialog));
    });

    document.querySelectorAll('dialog').forEach((dialog) => {
      dialog.addEventListener('click', (event) => {
        if (event.target === dialog) dialog.close();
      });
    });

    $('profile-tier').addEventListener('change', updateTierHint);

    $('profile-clear-pin').addEventListener('change', (event) => {
      const input = $('profile-pin');
      if (event.target.checked) {
        input.value = '';
        input.disabled = true;
      } else {
        input.disabled = false;
      }
    });

    $('profile-clear-token').addEventListener('change', (event) => {
      const input = $('profile-token');
      if (event.target.checked) {
        input.value = '';
        input.disabled = true;
      } else {
        input.disabled = false;
      }
    });
  }

  async function init() {
    setView('boot');
    wireEvents();

    try {
      state.status = await api('/subdriver/api/status', { auth: false });
    } catch (error) {
      showAuth('login');
      $('auth-subtitle').textContent = 'Cannot reach the Subdriver server. Check that it is running, then reload this page.';
      notifyError(error);
      return;
    }

    if (state.status.setupRequired) {
      showAuth('setup');
      return;
    }

    if (state.token) {
      try {
        const me = await api('/subdriver/api/auth/me', { skipSessionExpiry: true });
        if (me.tokenScope === 'ACCOUNT' && me.account && me.account.role === 'ADMIN') {
          state.me = me;
          await enterApp();
          return;
        }
        clearSession();
        showAuth('login');
        toast('This page needs an admin account token. Sign in again.', 'error');
        return;
      } catch (error) {
        clearSession();
        showAuth('login');
        if (error.status !== 401) toast('Saved session could not be checked. Sign in again.', 'error');
        return;
      }
    }

    showAuth('login');
  }

  document.addEventListener('DOMContentLoaded', init);
})();
