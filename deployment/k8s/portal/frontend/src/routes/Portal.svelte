<script>
  import { onMount } from 'svelte';
  import LogsPanel from './LogsPanel.svelte';
  import TerminalPanel from './TerminalPanel.svelte';
  import './portal.css';

  let { section } = $props();
  let isHome = $derived(section === 'home');
  let isProfile = $derived(section === 'profile');
  let isTerminal = $derived(section === 'terminal');
  let pageName = $derived({ home: 'Overview', profile: 'Profile', terminal: 'Terminal', keys: 'Connection', logs: 'Logs' }[section]);
  let helpMenu = $state();
  let settingsMenu = $state();
  const fishShapes = [
    ['       /\\___', '  /|__/     `-.', ' <   ((     o  >', '  \\|  `-------\''],
    ['   .-~~~~-.   /|', ' <  o  ))  `-< |', '   `-.___.-\'  \\|'],
    ['      __/\\__', '  }--\'  ))  o\\', '  }--.__  ___/', '        \\/'],
    ['   __/\\___    /|', ' < o   )) `--< |', '   `--------\' \\|'],
    ['><(((o>'],
    ['<o))><'],
  ];
  let fish = $state([]);

  function openMenu(event) {
    if (event.pointerType !== 'mouse') return;
    const menu = event.currentTarget;
    const other = menu === helpMenu ? settingsMenu : helpMenu;
    if (other) other.open = false;
    menu.open = true;
  }

  function closeMenu(event) {
    if (event.pointerType === 'mouse' && !event.currentTarget.contains(document.activeElement)) {
      event.currentTarget.open = false;
    }
  }

  function escapeMenu(event) {
    if (event.key !== 'Escape') return;
    const menu = [helpMenu, settingsMenu].find(item => item?.open && item.contains(document.activeElement));
    if (menu) {
      menu.open = false;
      menu.querySelector('summary').focus();
    } else {
      for (const item of [helpMenu, settingsMenu]) if (item) item.open = false;
    }
  }

  const descriptions = {
    Ready: 'Your daemon is running and accepting connections.',
    Starting: 'Waiting for the worker to become ready.',
    Stopping: 'Waiting for the worker to shut down.',
    Stopped: 'Your files and saved sessions are still on disk.',
    Error: 'The daemon could not become ready. Refresh to check again.'
  };
  let dashboard = $state(null);
  let openWebAfterLogin = $state(false);
  let loaded = $state(false);
  let busy = $state('');
  let error = $state('');
  let name = $state('');
  let lifetime = $state('30');
  let tokenDialog = $state();
  let revokeDialog = $state();
  let tokenToRevoke = $state(null);
  let tokenRevoked = $state(false);
  let token = $state('');
  let copied = $state('');
  let methods = $state(null);
  let username = $state('');
  let password = $state('');
  let daemonSettings = $state(false);
  let settingsDialog = $state();
  let powerDialog = $state();
  let powerAction = $state('stop');
  let powerLabel = $derived(powerAction === 'restart' ? 'Restart' : 'Stop');
  let selectedImage = $state('');
  let copyTimer;
  let status = $derived(dashboard?.status);
  let vmStatus = $derived(dashboard?.vm_status);
  let vmOff = $derived(vmStatus === 'Stopped' || vmStatus === 'Stopping');
  let changing = $derived([status, vmStatus].some(state => state === 'Starting' || state === 'Stopping') || dashboard?.volume === 'Deleting');
  let stoppingVM = $derived(powerAction === 'stop-vm');
  let canConfirm = $derived(stoppingVM ? !vmOff : powerAction === 'restart' ? ['Ready', 'Error'].includes(status) : !['Stopped', 'Stopping'].includes(status));
  let lastExit = $derived(dashboard?.runtime?.last_exit);
  let terminalPage = $derived(isTerminal && dashboard?.terminal_enabled);
  let locked = $derived(dashboard?.reset_pending || dashboard?.volume === 'Deleting');

  function openTokenDialog() {
    token = '';
    copied = '';
    name = '';
    lifetime = '30';
    tokenDialog.showModal();
  }

  function closeTokenDialog() {
    token = '';
    copied = '';
    tokenDialog.close();
  }

  function expiryLabel(expiry) {
    if (!expiry) return 'Never expires';
    const date = new Intl.DateTimeFormat('en', { dateStyle: 'medium' }).format(expiry * 1000);
    return `${expiry * 1000 <= Date.now() ? 'Expired' : 'Expires'} ${date}`;
  }

  function capacity(quantity) {
    const kibibytes = /^(\d+)Ki$/.exec(quantity);
    if (kibibytes && Number(kibibytes[1]) >= 1024) {
      return `${new Intl.NumberFormat('en', { maximumFractionDigits: 1 }).format(Number(kibibytes[1]) / 1024)} MiB`;
    }
    return quantity.replace(/^(\d+(?:\.\d+)?)([KMGTPE]i?)?$/, '$1 $2B');
  }

  function openDaemonSettings() {
    selectedImage = dashboard.image;
    settingsDialog.showModal();
    daemonSettings = true;
  }

  function confirmPowerAction(kind) {
    powerAction = kind;
    powerDialog.showModal();
  }

  function deleteVolume() {
    const confirmation = prompt('Permanently delete the entire VM disk, including installed software, files and sessions? Type DELETE to confirm.');
    if (confirmation === 'DELETE') action('delete-volume', { confirmation });
  }

  async function check(response) {
    if (response.ok) return response;
    if (response.status === 401) {
      dashboard = null;
      token = '';
      throw new Error('Your session expired. Sign in again to continue.');
    }
    const body = await response.json().catch(() => null);
    throw new Error(body?.error || 'The portal could not complete this request. Try again.');
  }

  async function updateDashboard() {
    const response = await fetch('/api/daemon', { headers: busy === 'poll' ? { 'X-SOS-Poll': '1' } : {} });
    if (response.status === 401) {
      if (dashboard) await check(response);
      return;
    }
    dashboard = await (await check(response)).json();
    return dashboard.vm_status;
  }

  async function loadPortal() {
    openWebAfterLogin = new URLSearchParams(location.search).get('open') === 'webapp';
    await updateDashboard();
    methods = await (await check(await fetch('/api/auth'))).json();
  }

  function signIn(event) {
    event.preventDefault();
    run('login', async () => {
      try {
        const response = await fetch('/api/auth/login', {
          method: 'POST', body: new URLSearchParams({ username, password })
        });
        if (response.status === 401) throw new Error('Incorrect username or password.');
        await check(response);
        if (openWebAfterLogin) { location.assign('/webapp/'); return; }
        await updateDashboard();
      } finally {
        password = '';
      }
    });
  }

  async function run(label, operation) {
    if (busy) return;
    busy = label;
    error = '';
    try {
      await operation();
    } catch (failure) {
      error = failure instanceof TypeError ? 'Could not reach the portal. Check your connection and try again.' : failure.message;
    } finally {
      loaded = true;
      busy = '';
    }
  }

  async function action(kind, fields = {}) {
    await run(kind, async () => {
      const response = await check(await fetch(`/actions/${kind}`, {
        method: 'POST',
        body: new URLSearchParams({ csrf: dashboard.csrf, ...fields })
      }));
      if (kind === 'logout') {
        dashboard = null;
        token = '';
        name = '';
        daemonSettings = false;
        return;
      }
      if (kind === 'issue') {
        ({ token } = await response.json());
        copied = '';
        name = '';
      }
      if (kind === 'revoke') {
        tokenRevoked = true;
        dashboard.tokens = dashboard.tokens.filter(entry => entry.id !== fields.token_id);
      }
      await updateDashboard();
    });
  }

  async function copy(value, field) {
    try {
      await navigator.clipboard.writeText(value);
      copied = field;
      clearTimeout(copyTimer);
      copyTimer = setTimeout(() => copied = '', 2000);
    } catch {
      error = 'Clipboard unavailable. Select the text and copy it manually.';
    }
  }

  onMount(() => {
    const firstArrival = Math.floor(Math.random() * fishShapes.length);
    fish = fishShapes.map((shape, index) => {
      const duration = 90 + Math.random() * 45;
      const arrival = (index - firstArrival + fishShapes.length) % fishShapes.length;
      // Start most fish mid-crossing and stagger the two entering from the edges.
      const delay = arrival < 2 ? 1 + arrival * 4 + Math.random() * 3 : -duration * (.18 + Math.random() * .64);
      return {
        artwork: shape.join('\n'),
        top: `${10 + index * 13 + Math.random() * 10}%`,
        delay: `${delay}s`,
        duration: `${duration}s`,
        direction: index % 2 ? 'reverse' : 'normal'
      };
    });
    run('refresh', loadPortal);
    const poll = setInterval(() => {
      if (!busy && changing) run('poll', updateDashboard);
    }, 3500);
    const statusPoll = setInterval(() => {
      if (dashboard && !busy && !changing) {
        run('poll', updateDashboard);
      }
    }, 15000);
    return () => { clearInterval(poll); clearInterval(statusPoll); clearTimeout(copyTimer); };
  });
</script>

<svelte:head>
  <title>Sos Portal | {pageName}</title>
  <link rel="icon" href="/brand/favicon.png" type="image/png" sizes="64x64" />
  <meta name="description" content="Manage your SOS daemon and integration tokens." />
  {#if dashboard?.session_duration}
    <meta name="sos-session" content={dashboard.csrf} data-duration={dashboard.session_duration} />
  {/if}
</svelte:head>

<svelte:window onkeydown={escapeMenu} />

{#snippet powerState(state, title)}
  <div class="daemon-state" data-status={state} {title} role="status">
    <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
      {#if state === 'Ready'}<path d="m3 8 3 3 7-7" />
      {:else if state === 'Stopped'}<rect x="4" y="4" width="8" height="8" rx="1" />
      {:else if state === 'Error'}<path d="M8 3v6m0 3h.01" />
      {:else}<circle cx="8" cy="8" r="5" /><path d="M8 5v3l2 1" />{/if}
    </svg>
    {state === 'Ready' ? 'Running' : state}
  </div>
{/snippet}

<div class="code-sea" aria-hidden="true">
  {#each fish as swimmer}
    <span style:--fish-top={swimmer.top} style:--fish-delay={swimmer.delay}
          style:--fish-duration={swimmer.duration} style:--fish-direction={swimmer.direction}>{swimmer.artwork}</span>
  {/each}
</div>

{#if dashboard}
  <header class="bar">
    <div class="bar-inner">
      <a class="brand" href="/" data-sveltekit-reload={isTerminal || undefined} aria-label="SOS Portal home">
        <img src="/brand/sos-wordmark.png" width="75" height="32" alt="" />
      </a>
      <div class="account"><a href="/settings/profile" data-sveltekit-reload={isTerminal || undefined} aria-current={isProfile ? 'page' : undefined} title={dashboard.account}>{dashboard.account}</a><button class="quiet" disabled={!!busy} onclick={() => action('logout')}>Sign out</button></div>
    </div>
  </header>
{/if}

<div class="shell portal-layout" class:authenticated={!!dashboard} class:terminal-layout={terminalPage}>
  {#if dashboard}
    <aside class="sidebar">
      <div class="daemon-summary sidebar-daemon">
        <img class="daemon-icon" src="/brand/favicon.png" alt="" width="36" height="36" />
        <div>
          <div class="sidebar-daemon-title">Daemon</div>
          {@render powerState(status, descriptions[status])}
        </div>
      </div>
      <nav aria-label="Portal" class="portal-nav">
        <a href="/" data-sveltekit-reload={isTerminal || undefined} aria-current={isHome ? 'page' : undefined}>Overview</a>
        <a href="/connection-keys" data-sveltekit-reload={isTerminal || undefined} aria-current={section === 'keys' ? 'page' : undefined}>Connection</a>
        {#if dashboard.terminal_enabled}<a href="/terminal" data-sveltekit-reload aria-current={isTerminal ? 'page' : undefined}>Terminal</a>{/if}
        <a href="/logs" data-sveltekit-reload={isTerminal || undefined} aria-current={section === 'logs' ? 'page' : undefined}>Logs</a>
        {#if dashboard.webapp_enabled}<a href="/webapp/" target="_blank" rel="noopener"><span aria-hidden="true">↳</span> Open webapp</a>{/if}
      </nav>
      <nav class="sidebar-tools" aria-label="Help and settings">
        <details bind:this={helpMenu} onpointerenter={openMenu} onpointerleave={closeMenu}>
          <summary>Help</summary>
          <div class="sidebar-flyout">
            <a href="https://limpidd.com/">SOS website</a>
            <a href="https://github.com/limpiddorg/sloporsane">GitHub</a>
          </div>
        </details>
        <details bind:this={settingsMenu} onpointerenter={openMenu} onpointerleave={closeMenu}>
          <summary class:current={isProfile}>Settings</summary>
          <div class="sidebar-flyout">
            <a href="/settings/profile" data-sveltekit-reload={isTerminal || undefined} aria-current={isProfile ? 'page' : undefined}>Profile</a>
          </div>
        </details>
      </nav>
    </aside>
  {/if}
<main class:guest={!dashboard}>
  {#if !loaded}
    <p class="notice" role="status">Checking your session…</p>
  {:else if !dashboard && methods}
    <img class="sign-in-logo" src="/brand/sos-wordmark.png" width="150" height="64" alt="SOS" />
    <section class="sign-in" aria-labelledby="sign-in-heading">
      <h1 id="sign-in-heading">Sign in</h1>
      {#if error}<p class="notice error" role="alert">{error}</p>{/if}
      {#if methods.password}
        <form method="post" action="/api/auth/login" onsubmit={signIn}>
          <label for="username">Username</label>
          <input id="username" name="username" autocomplete="username" bind:value={username} required />
          <label for="password">Password</label>
          <input id="password" name="password" type="password" autocomplete="current-password" bind:value={password} required />
          <button class="button primary" disabled={!!busy}>{busy === 'login' ? 'Signing in…' : 'Sign in'}</button>
        </form>
      {/if}
      {#if methods.sso}
        {#if methods.password}<p class="sign-in-divider">or</p>{/if}
        <a class="button" href={openWebAfterLogin ? '/login?open=webapp' : '/login'} data-sveltekit-reload>Continue with SSO <span aria-hidden="true">↗</span></a>
      {/if}
    </section>
  {:else if !dashboard}
    {#if error}<p class="notice error" role="alert">{error}</p>{/if}
    <button class="button" disabled={!!busy} onclick={() => run('refresh', loadPortal)}>Try again</button>
  {:else if terminalPage}
    <TerminalPanel status={vmStatus} refresh={updateDashboard} onclose={() => run('poll', updateDashboard)} />
  {:else if dashboard}
    {#if isProfile}
    <div class="page-heading">
      <h1>{pageName}</h1>
    </div>
    {/if}
    {#if error}<p class="notice error" role="alert">{error}</p>{/if}
    <div class="dashboard-panels" aria-busy={!!busy && busy !== 'poll'}>
      {#if isHome}
      <section class="card daemon-card" aria-labelledby="vm-heading">
        <div class="daemon-header">
          <div class="daemon-summary">
            <div>
              <h1 id="vm-heading">Virtual machine</h1>
              {@render powerState(vmStatus, 'Virtual machine status')}
            </div>
          </div>
          <div class="daemon-details">
            <div class="daemon-worker">{dashboard.worker_name}</div>
            <dl>
              <div><dt>RAM</dt><dd>{dashboard.memory_used ? `${capacity(dashboard.memory_used)} / ` : ''}{dashboard.memory_limit ? capacity(dashboard.memory_limit) : 'No limit'}</dd></div>
              <div><dt>Disk total</dt><dd>{dashboard.disk_capacity ? capacity(dashboard.disk_capacity) : dashboard.volume === 'Missing' ? 'No volume' : 'Not available'}</dd></div>
            </dl>
          </div>
        </div>
        <div class="actions daemon-actions">
          {#if vmOff}
            <button class="button daemon-power" disabled={!!busy || locked || vmStatus !== 'Stopped' || status !== 'Stopped'} onclick={() => action('start-vm')}>Start VM</button>
          {:else}
            <button class="button daemon-power" aria-haspopup="dialog" disabled={!!busy || locked} onclick={() => confirmPowerAction('stop-vm')}>Stop VM</button>
          {/if}
        </div>
      </section>
      <section class="card daemon-card" aria-labelledby="daemon-heading">
        <div class="daemon-header">
          <div class="daemon-summary">
            <img class="daemon-icon" src="/brand/favicon.png" alt="" width="56" height="56" />
            <div>
              <h2 id="daemon-heading">Daemon</h2>
              {@render powerState(status, descriptions[status])}
            </div>
          </div>
          <div class="daemon-details">
            <div class="daemon-image">
              <svg width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.2" stroke-linejoin="round" aria-hidden="true">
                <path d="m8 1.5 5.5 3.25v6.5L8 14.5l-5.5-3.25v-6.5L8 1.5Zm-5.5 3.25L8 8l5.5-3.25M8 8v6.5" />
              </svg>
              {dashboard.image}
            </div>
          </div>
        </div>
        {#if lastExit && (lastExit.exit_code !== 0 || lastExit.reason === 'OOMKilled')}
          <div class="notice error" role="status">
            {lastExit.reason === 'OOMKilled' ? 'The daemon ran out of memory (OOMKilled).' : `The daemon stopped unexpectedly (${lastExit.reason}, exit ${lastExit.exit_code}).`}
            <a href="/logs?source=previous">View previous logs</a>
          </div>
        {/if}
        <div class="actions daemon-actions">
          {#if status === 'Stopped' || status === 'Stopping'}
            <button class="button daemon-power" disabled={!!busy || locked || status === 'Stopping' || vmStatus !== 'Ready'} onclick={() => action('start')}>
              <svg width="16" height="16" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true"><path d="M4 3.2a.8.8 0 0 1 1.2-.7l7 4.8a.8.8 0 0 1 0 1.4l-7 4.8a.8.8 0 0 1-1.2-.7z" /></svg>
              Start daemon
            </button>
          {:else}
            <button class="button daemon-power" aria-haspopup="dialog" disabled={!!busy || locked} onclick={() => confirmPowerAction('stop')}>
              <svg width="16" height="16" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true"><rect x="3.5" y="3.5" width="9" height="9" rx="1.5" /></svg>
              Stop daemon
            </button>
          {/if}
          <button class="button daemon-restart" aria-haspopup="dialog" disabled={!!busy || locked || !['Ready', 'Error'].includes(status)} onclick={() => confirmPowerAction('restart')}>
            <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M13.5 2.5v4h-4m4-.4a5.5 5.5 0 1 0 0 4" /></svg>
            Restart
          </button>
          <button class="quiet daemon-gear" type="button" aria-label="Daemon settings" title="Daemon settings" aria-haspopup="dialog" aria-expanded={daemonSettings} aria-controls="daemon-settings" onclick={openDaemonSettings}>
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M10 3h4l.5 2.5 1.5.9 2.4-.8 2 3.4-1.9 1.7v1.8l1.9 1.7-2 3.4-2.4-.8-1.5.9-.5 2.5h-4l-.5-2.5-1.5-.9-2.4.8-2-3.4 1.9-1.7v-1.8L3.6 9l2-3.4 2.4.8 1.5-.9z" /><circle cx="12" cy="11.6" r="3" />
            </svg>
          </button>
        </div>
        <dialog class="card portal-dialog power-dialog" aria-labelledby="power-title" aria-describedby="power-description" bind:this={powerDialog}>
          <h2 id="power-title">{powerLabel} the {stoppingVM ? 'virtual machine' : 'daemon'}?</h2>
          <p id="power-description">{stoppingVM ? 'This stops the daemon, terminal and all services on the VM. Your disk will be kept.' : 'Active daemon work will be interrupted. The VM, terminal and other services will keep running.'}</p>
          <div class="actions">
            <button type="button" class="button" onclick={() => powerDialog.close()}>Cancel</button>
            <button type="button" class="button primary" disabled={!!busy || locked || !canConfirm} onclick={() => { powerDialog.close(); action(powerAction); }}>{powerLabel}</button>
          </div>
        </dialog>
        <dialog id="daemon-settings" class="card portal-dialog daemon-settings" aria-labelledby="daemon-settings-title" bind:this={settingsDialog} onclose={() => daemonSettings = false}>
          <div class="card-heading">
            <h2 id="daemon-settings-title">Daemon settings</h2>
          </div>
          {#if error}<p class="notice error" role="alert">{error}</p>{/if}
          <h3>Daemon image (keeps the VM operating system)</h3>
          <p>Current: <code>{dashboard.image}</code></p>
          <form onsubmit={(event) => { event.preventDefault(); if (!busy && !locked && selectedImage && selectedImage !== dashboard.image && confirm('Change the daemon image? Active work will be interrupted. Files and saved sessions will be kept.')) action('change-image', { image: selectedImage }); }}>
            <div class="create-row">
              <select aria-label="Daemon image" bind:value={selectedImage} disabled={!!busy || locked}>
                {#each dashboard.images as image}<option value={image}>{image}</option>{/each}
              </select>
              <button class="button" disabled={!!busy || locked || !selectedImage || selectedImage === dashboard.image}>Change image</button>
            </div>
          </form>
          <div class="volume-danger">
            <h3>VM disk (operating system and data)</h3>
            <p>{dashboard.reset_pending ? 'Retry deletion to finish the previous request.' : dashboard.volume === 'Deleting' ? 'Disk deletion is in progress.' : dashboard.volume === 'Missing' ? 'Starting the VM will create a fresh disk.' : 'Deleting the disk permanently removes installed software, files and saved sessions. Stop the VM first.'}</p>
            <button class="button destructive" disabled={!!busy || vmStatus !== 'Stopped' || status !== 'Stopped' || (!dashboard.reset_pending && dashboard.volume !== 'Present')} onclick={deleteVolume}>Delete VM disk</button>
          </div>
          <div class="daemon-settings-footer">
            <button type="button" class="quiet" onclick={() => settingsDialog.close()}>Close</button>
          </div>
        </dialog>
      </section>
      {:else if isProfile}
      <section class="card" aria-labelledby="profile-heading">
        <h2 id="profile-heading">Account</h2>
        <p>{dashboard.account}</p>
      </section>
      {:else if isTerminal}
      <p class="notice">The terminal is not enabled on this portal.</p>
      {:else if section === 'logs'}
      {#key dashboard.worker_name}
        <LogsPanel {dashboard} {capacity} {check} />
      {/key}
      {:else}
      {#snippet copyIcon(done)}
        <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          {#if done}<path d="m3 8 3 3 7-7" />
          {:else}<rect x="5.5" y="5.5" width="8" height="8" rx="1.5" /><path d="M10.5 3.5a1 1 0 0 0-1-1h-6a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1" />{/if}
        </svg>
      {/snippet}
      <section class="card connection-card" aria-label="Connection">
        <div class="card-heading">
          <h2>WebSocket URL</h2>
        </div>
        <div class="copy-row"><code>{dashboard.endpoint}</code><button class="button icon-button connection-icon" aria-label={copied === 'endpoint' ? 'URL copied' : 'Copy URL'} title="Copy URL" onclick={() => copy(dashboard.endpoint, 'endpoint')}>{@render copyIcon(copied === 'endpoint')}</button></div>
        <div class="card-heading connection-tokens">
          <h2>Tokens</h2>
          <button type="button" class="button new-key" aria-haspopup="dialog" disabled={!!busy} onclick={openTokenDialog}>
            <svg width="18" height="18" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" aria-hidden="true"><path d="M8 3v10M3 8h10" /></svg>
            New
          </button>
        </div>
        {#if dashboard.tokens.length}
          <ul class="token-list">
            {#each dashboard.tokens as entry (entry.id)}
              <li>
                <div>
                  <div class="token-heading"><strong>{entry.name}</strong><span>{entry.renewable ? 'Renews on connection · ' : ''}{expiryLabel(entry.expires_at)}</span></div>
                  <code class="token-preview">{entry.prefix ?? ''}••••••••</code>
                </div>
                <button class="button icon-button connection-icon" aria-label={`Revoke ${entry.name}`} title="Revoke token" aria-haspopup="dialog" disabled={!!busy} onclick={() => { tokenToRevoke = entry; tokenRevoked = false; revokeDialog.showModal(); }}>
                  <svg width="18" height="18" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2.5 4h11m-7-2h3m-6 2 .7 9h7.6l.7-9M6.5 6.5v4m3-4v4" /></svg>
                </button>
              </li>
            {/each}
          </ul>
        {:else}
          <p class="empty">No tokens yet. Create one to connect a client.</p>
        {/if}
        <dialog class="card portal-dialog token-dialog" aria-labelledby="token-title" bind:this={tokenDialog} oncancel={(event) => { event.preventDefault(); if (busy !== 'issue') closeTokenDialog(); }}>
          <h2 id="token-title">{token ? 'Copy your new token' : 'Create token'}</h2>
          {#if error}<p class="notice error" role="alert">{error}</p>{/if}
          {#if token}
            <p>This is the only time it will be shown.</p>
            <div class="copy-row"><code>{token}</code><button class="button icon-button connection-icon" aria-label={copied === 'token' ? 'Token copied' : 'Copy token'} title="Copy token" onclick={() => copy(token, 'token')}>{@render copyIcon(copied === 'token')}</button></div>
            <div class="actions token-footer"><button type="button" class="button" onclick={closeTokenDialog}>Close</button></div>
          {:else}
            <form onsubmit={(event) => { event.preventDefault(); if (name.trim()) action('issue', { name, expires_in: lifetime }); }}>
              <label for="token-name">Name</label>
              <input id="token-name" bind:value={name} maxlength="64" placeholder="e.g. Laptop TUI" required />
              <label for="token-lifetime">Expires in</label>
              <select id="token-lifetime" bind:value={lifetime}>
                <option value="7">7 days</option><option value="30">30 days</option><option value="90">90 days</option><option value="never">Never</option>
              </select>
              <div class="actions token-footer">
                <button type="button" class="button" disabled={busy === 'issue'} onclick={closeTokenDialog}>Cancel</button>
                <button class="button primary" disabled={!!busy || !name.trim()}>{busy === 'issue' ? 'Creating…' : 'Create token'}</button>
              </div>
            </form>
          {/if}
        </dialog>
        <dialog class="card portal-dialog power-dialog" aria-labelledby="revoke-title" bind:this={revokeDialog}>
          <h2 id="revoke-title">{tokenRevoked ? 'Token revoked' : 'Revoke token?'}</h2>
          {#if error}<p class="notice error" role="alert">{error}</p>{/if}
          {#if tokenRevoked}
            {#if status === 'Stopped' || status === 'Stopping'}
              <p>No restart is needed while the daemon is stopped or stopping.</p>
            {:else}
              <p>Already-open connections stay active after revocation. Restart the daemon to close all connections and interrupt active work.</p>
            {/if}
            <div class="actions">
              <button type="button" class="button" onclick={() => revokeDialog.close()}>Close</button>
              {#if status !== 'Stopped' && status !== 'Stopping'}
                <button type="button" class="button primary" disabled={!!busy || locked} onclick={() => { revokeDialog.close(); action('restart'); }}>Restart daemon</button>
              {/if}
            </div>
          {:else}
            <p>New connections using <strong>{tokenToRevoke?.name}</strong> will stop working after the daemon receives the update.</p>
            {#if tokenToRevoke?.renewable}<p>This also prevents the device from renewing its key.</p>{/if}
            <div class="actions">
              <button type="button" class="button" onclick={() => revokeDialog.close()}>Cancel</button>
              <button type="button" class="button destructive" disabled={!!busy} onclick={() => action('revoke', { token_id: tokenToRevoke.id })}>Revoke token</button>
            </div>
          {/if}
        </dialog>
      </section>
      {/if}
    </div>
  {/if}
</main>
</div>

