<script lang="ts">
  import { onMount } from 'svelte';
  import { ArrowUpRight, AtSign, Braces } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import CopyField from './CopyField.svelte';
  import HookEditor, { type Editor } from './HookEditor.svelte';
  import { postHook, slackAuthorization, type HookAction, type Hooks } from './hooks';
  import { sectionLabel, type Crewmate, type PanelProps } from './types';

  let { crewmate, busy, onedit, oncommand, onselect, connection }: PanelProps & { crewmate: Crewmate } = $props();
  type Server = { name: string; state: string; config: { enabled: boolean } };
  let servers = $state.raw<Server[]>([]), listError = $state(false);
  const managed = document.querySelector<HTMLMetaElement>('meta[name="sos-managed"]')?.content;
  const lifetime = new AbortController();
  let hooks = $state.raw<Hooks>(), editor = $state.raw<Editor>();
  let pending = $state(false), error = $state('');
  let authorization = $state.raw<Window | null>(null);
  const slack = $derived(hooks?.slack);
  const disabled = $derived(busy || pending || !!authorization);

  onMount(() => {
    refresh();
    return () => lifetime.abort();
  });

  export function refresh() {
    if (crewmate.disabledMcps) {
      void connection.request('mcp.list', { crewmateId: crewmate.id }).then(result => {
        servers = result.servers;
        listError = false;
      }).catch(() => listError = true);
    }
    if (managed && !pending && !editor) void load();
  }

  async function request(action: HookAction) {
    if (!managed || pending) throw new Error('Webhook settings unavailable.');
    pending = true;
    error = '';
    try {
      const result = await postHook(managed, crewmate.id, action, lifetime.signal);
      if (lifetime.signal.aborted) throw new Error('Profile closed.');
      // Do not retain the signing secret or authorization URL in Profile state.
      const { url, custom, slack } = result;
      if (action.action !== 'options') hooks = { url, custom, slack };
      return result;
    } finally { pending = false; }
  }

  function authorizationFailed(popup: Window) {
    if (popup.closed) return true;
    // The portal redirects denials to this same-origin page. Slack itself is cross-origin.
    try { return popup.location.pathname === '/slack/failed'; }
    catch { return false; }
  }

  async function load() {
    try {
      const result = await request({ action: 'get' });
      if (authorization && result.slack.workspace) {
        authorization = null;
        editor = { kind: 'mentions' };
      } else if (authorization && authorizationFailed(authorization)) {
        authorization = null;
        error = 'Slack authorization failed or was cancelled. Choose Connect to try again.';
      }
    } catch { error = 'Could not load webhooks. Refresh to try again.'; }
  }

  async function connect() {
    // Open synchronously for popup blockers, sever the opener before navigating away.
    const popup = window.open('about:blank', '_blank', 'popup,width=600,height=720');
    if (!popup) { error = 'Allow popups to connect Slack.'; return; }
    popup.opener = null;
    try {
      const result = await request({ action: 'connect' });
      popup.location.replace(slackAuthorization(result.authorize));
      authorization = popup;
    } catch {
      popup.close();
      error = 'Could not start Slack authorization. Refresh and try again.';
    }
  }

  $effect(() => {
    if (!authorization) return;
    const check = () => { if (!pending) void load(); };
    window.addEventListener('focus', check);
    const poll = setInterval(check, 3000);
    const timeout = setTimeout(() => {
      authorization = null;
      error = 'Slack authorization was not confirmed. Refresh to check the connection.';
    }, 300000);
    return () => { window.removeEventListener('focus', check); clearInterval(poll); clearTimeout(timeout); };
  });

  async function toggleReplies() {
    if (!slack?.channel) return;
    if (!slack.replies) { editor = { kind: 'mentions', grant: true }; return; }
    try {
      await request({ action: 'save', channel: slack.channel.id, senders: (slack.people ?? []).map(p => p.id), replies: false });
    } catch { error = 'Could not confirm that replies are off. Refresh to check.'; }
  }
</script>

{#snippet slackIcon()}
  <svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true">
    {#each ['#36c5f0', '#2eb67d', '#ecb22e', '#e01e5a'] as fill, i}
      <g {fill} transform={`rotate(${90 * i} 12 12)`}>
        <rect x="0" y="6.4" width="11.4" height="5" rx="2.5"/><path d="M11.4 2.5A2.5 2.5 0 1 0 8.9 5H11.4Z"/>
      </g>
    {/each}
  </svg>
{/snippet}

<div class="profile">
  <section>
    <div class="row"><h1>Profile</h1>
      <Button disabled={busy} onclick={() => onedit(crewmate)}><Icon name="pencil" size="sm" /> Edit profile</Button>
    </div>
    <p class="mission"><strong>{crewmate.name}</strong>{crewmate.prompt}</p>
  </section>
  <section>
    <div class="heading"><h2>MCPs</h2><p>Choose which tools {crewmate.name} can use. Other Crewmates are unaffected.</p></div>
    <div class="row item">
      {@render slackIcon()}
      <div class="title">
        <strong>Slack</strong>
        <p class:connected={!!slack?.workspace}>
          {#if slack?.workspace}Connected to {slack.workspace}
          {:else if authorization}Finish authorizing in Slack. Close the popup to return here.
          {:else if !managed}Open the managed portal to connect Slack.
          {:else if !slack}{pending ? 'Loading Slack settings…' : 'Slack settings unavailable.'}
          {:else if !slack.available}Slack isn’t configured on this portal.
          {:else}Receive @mentions and optionally reply in the same thread.{/if}
        </p>
      </div>
      {#if slack?.workspace}
        <Button variant="ghost" {disabled} onclick={() => editor = { kind: 'disconnect' }}>Disconnect</Button>
        {#if slack.channel}
          <label class="ds-choice ds-switch">Thread replies
            <input type="checkbox" role="switch" checked={!!slack.replies} {disabled}
              onclick={event => { event.preventDefault(); void toggleReplies(); }} />
          </label>
        {/if}
      {:else if authorization}
        <Button onclick={() => authorization = null}>Stop waiting</Button>
      {:else}
        <Button variant="primary" disabled={disabled || !slack?.available} onclick={connect}>Connect <ArrowUpRight size={14} /></Button>
      {/if}
    </div>
    {#if !crewmate.disabledMcps}
      <p>Update the daemon to manage MCPs for this Crewmate.</p>
    {:else if listError}
      <p role="alert">MCPs unavailable. Refresh to try again.</p>
    {:else}
      {#each servers as server (server.name)}
        {@const available = server.state === 'connected' && server.config.enabled}
        {@const enabled = available && !crewmate.disabledMcps.includes(server.name)}
        <div class="row item">
          <Icon name={server.name.toLowerCase() === 'github' ? 'branch' : server.name.toLowerCase() === 'docs' ? 'plan' : 'terminal'} size="lg" />
          <strong>{server.name}</strong>
          <p class="title">{available ? 'Connected' : !server.config.enabled ? 'Disabled globally' : 'Disconnected'}</p>
          <label class="ds-choice ds-switch"><span class="sr-only">{server.name}</span>
            <input type="checkbox" role="switch" checked={enabled} disabled={busy || !available}
              onclick={event => { event.preventDefault(); oncommand('mcps', { crewmateId: crewmate.id, server: server.name, enabled: !enabled }); }} />
          </label>
        </div>
      {/each}
    {/if}
  </section>
  <section>
    <div class="heading"><h2>Webhooks</h2>
      <p>{!managed ? 'Webhooks are available in the managed portal.' : slack?.available
        ? 'One URL for all custom sources. Slack connects automatically.' : 'One URL for all custom sources.'}</p>
    </div>
    {#if error}<p role="alert">{error}</p>{/if}
    {#if hooks}
      <div class="url"><CopyField label="Webhook URL" value={hooks.url} /></div>
      {#if slack?.workspace}
        <div class="row item">
          <AtSign size={20} strokeWidth={1.5} />
          <div class="title"><strong>Slack mentions</strong>
            <p>{#if slack.channel}@SOS in #{slack.channel.name} · {(slack.people ?? []).map(p => p.name).join(', ')} · {slack.replies ? 'Thread replies allowed' : 'Inbound only'}
              {:else}No channel or people selected.{/if}</p>
          </div>
          <Button {disabled} onclick={() => editor = { kind: 'mentions' }}>{slack.channel ? 'Edit' : 'Set up'}</Button>
        </div>
      {/if}
      <div class="row item">
        <Braces size={20} strokeWidth={1.5} />
        <div class="title"><strong>Custom</strong><p>Receive signed JSON from another service.</p></div>
        <Button {disabled} onclick={() => editor = { kind: 'add' }}><Icon name="plus" size="sm" /> Add source</Button>
      </div>
      {#each hooks.custom as source (source.name)}
        <div class="row item">
          <Icon name="lock" size="lg" />
          <div class="title"><strong>{source.name}</strong><p>Signed JSON from {source.sender} · {source.conversation} · Inbound only</p></div>
          <button type="button" class="icon-control trash" aria-label={`Remove source: ${source.name}`} {disabled}
            onclick={() => editor = { kind: 'remove', name: source.name }}><Icon name="trash" /></button>
        </div>
      {/each}
    {:else if pending}<p role="status">Loading webhooks…</p>{/if}
  </section>
  <div class="profile-links">
    {#each ['memory', 'cocrewmates', 'flows', 'history'] as key}
      <button type="button" class="link" onclick={() => onselect(crewmate.id, key)}>
        {key === 'history' ? 'Review revision history' : sectionLabel(key)} <Icon name="chevronRight" size="sm" />
      </button>
    {/each}
  </div>
</div>

{#if editor && slack}
  <HookEditor {editor} {slack} {slackIcon} crewmate={crewmate.name} {request} onclose={() => editor = undefined} />
{/if}

<style>
  .profile { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-8); max-width: 47rem; }
  .row, .heading, .link { display: flex; align-items: center; gap: var(--space-4); }
  h1, .title { flex: 1; min-width: 0; }
  .heading { align-items: baseline; flex-wrap: wrap; margin-bottom: var(--space-4); }
  h2 { font-size: var(--text-prose-section); }
  p { color: var(--color-text-secondary); font-size: var(--text-control); line-height: var(--leading-code); }
  .mission { margin-top: var(--space-4); font-size: var(--text-subsection); line-height: var(--leading-subsection); white-space: pre-wrap; }
  .mission strong { margin-right: var(--space-4); color: var(--color-text-primary); }
  .item { padding-block: var(--space-4); border-top: 1px solid var(--border-default); }
  .item > :global(.ds-icon), .item > :global(svg) { flex: none; color: var(--color-info); }
  .item strong { font-size: var(--text-subsection); font-weight: var(--font-weight-medium); }
  .title p { margin-top: var(--space-1); }
  .connected { color: var(--color-connected); }
  .url, [role='alert'] { margin-bottom: var(--space-5); }
  [role='alert'] { color: var(--color-attention); }
  .profile-links { display: flex; flex-wrap: wrap; gap: var(--space-4) var(--space-9); border-top: 1px solid var(--border-default); padding-top: var(--space-6); }
  .link { gap: var(--space-2); background: transparent; padding: 0; border: 0; color: var(--color-info); min-height: var(--control-height); }
  .link:last-child { margin-left: auto; }
  .link:hover { text-decoration: underline; }
  .ds-switch input:checked { background: var(--color-info); border-color: transparent; }
  .ds-switch input:checked::after { background: var(--color-on-accent); }
  @container (max-width: 620px) {
    .row { flex-wrap: wrap; }
    .title { flex-basis: 55%; }
    .link:last-child { margin-left: 0; }
    .profile-links { gap: var(--space-4); }
    .heading { gap: var(--space-2); }
  }
</style>
