<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './lib/Button.svelte';
  import BrowserTools from './lib/BrowserTools.svelte';
  import Composer from './lib/Composer.svelte';
  import Conversation from './lib/Conversation.svelte';
  import PlanningPane from './lib/PlanningPane.svelte';
  import ImplementationWorkspace from './lib/ImplementationWorkspace.svelte';
  import Notice from './lib/Notice.svelte';
  import ReadingPane from './lib/ReadingPane.svelte';
  import SessionSidebar from './lib/SessionSidebar.svelte';
  import { PreviewConnection } from './lib/connection';
  import { WorkspaceMemory } from './lib/workspace-memory.svelte';
  import { LocalFiles } from './lib/local-files.svelte';
  import type { Action, PreviewState } from './lib/protocol';

  const memory = new WorkspaceMemory();
  const files = new LocalFiles();
  let preview = $state.raw<PreviewState | null>(null);
  let phase = $state<'loading' | 'ready' | 'closed'>('loading');
  let busy = $state(false);
  let feedback = $state('');
  let connection: PreviewConnection;
  let historyMode: 'pushState' | 'replaceState' = 'replaceState';
  let requestedHash: string | null = null;
  let navigation = 0;
  let inspecting = $derived(!!preview && preview.view.tab === 'implement' && !!preview.implementation);
  let draftKey = $derived(preview?.draft?.key ?? null);

  function canonical(fragment: string) {
    if (location.hash !== fragment) history[historyMode](null, '', location.pathname + location.search + fragment);
    requestedHash = fragment;
  }
  function receive(next: PreviewState, initial: boolean) {
    memory.seed(next);
    preview = next;
    phase = 'ready';
    document.title = `[${next.session.status}] ${next.session.title} · SOS preview`;
    if (initial && location.hash && location.hash !== next.view.fragment) {
      requestedHash = null;
      navigateUrl();
      return;
    }
    canonical(next.view.fragment);
  }
  function start() {
    feedback = '';
    phase = 'loading';
    historyMode = 'replaceState';
    requestedHash = null;
    connection = new PreviewConnection({ state: receive, busy: value => busy = value,
      feedback: message => feedback = message,
      closed: () => { phase = 'closed'; memory.clear(); files.clear(); document.title = 'Preview ended · SOS'; } });
  }
  function send(action: Action, replace = false) {
    feedback = '';
    const isNavigation = action.action !== 'unavailable';
    const request = isNavigation ? ++navigation : navigation;
    if (isNavigation) {
      historyMode = replace ? 'replaceState' : 'pushState';
      if (!replace) requestedHash = null;
    }
    void connection.action(action).catch(error => {
      if (isNavigation && request === navigation && error.message !== 'View changed.' && preview) {
        historyMode = 'replaceState';
        canonical(preview.view.fragment);
      }
    });
  }
  function navigateUrl() {
    if (phase !== 'ready' || requestedHash === location.hash) return;
    requestedHash = location.hash;
    send({ action: 'navigate', data: { fragment: location.hash } }, true);
  }
  onMount(() => { start(); return () => { connection.close(); files.clear(); }; });
</script>

<svelte:window onhashchange={navigateUrl} onpopstate={navigateUrl} onpagehide={() => connection?.close()} />
<main class="native-shell">
  {#if preview}
    <SessionSidebar sessions={preview.sessions} selected={preview.session.id} disabled={phase !== 'ready'}
      onselect={session => send({ action: 'select_session', data: { session } })}
      onnew={() => send({ action: 'new_session', data: {} })} />
  {/if}
  <div class="native-workspace">
    <header class="workspace-header">
      <nav aria-label="Workspace tabs">
        <Button aria-pressed={preview?.view.tab === 'discussion'} disabled={!preview || phase !== 'ready'}
          onclick={() => send({ action: 'select_tab', data: { tab: 'discussion' } })}>Discussion</Button>
        {#if preview?.sessions.find(item => item.id === preview?.session.id)?.has_implementation}
          <Button aria-pressed={preview.view.tab === 'implement'} disabled={phase !== 'ready'}
            onclick={() => send({ action: 'select_tab', data: { tab: 'implement' } })}>Implement</Button>
        {/if}
      </nav>
      <span class="secondary">dev</span>
    </header>
    {#if phase === 'loading'}
      <Notice title="Loading preview">Connecting to synthetic fixtures…</Notice>
    {:else if phase === 'closed'}
      <div class="connection-notice"><Notice tone="attention" title="Preview disconnected">Local drafts and attachments are discarded. Restart explicitly; nothing is persisted.</Notice>
        <Button onclick={start}>Restart preview</Button></div>
    {/if}
    {#if preview}
      <div class="workspace-body" aria-busy={busy}>
        {#if inspecting && preview.implementation}
          <ImplementationWorkspace {preview} implementation={preview.implementation} {memory} disabled={phase !== 'ready'} onaction={send}
            onfeedback={message => feedback = message}
            loadDetail={id => connection.detail(id)} loadDirectory={(snapshot, path, all) => connection.directory(snapshot, path, all)}
            loadSyntax={key => connection.syntax(key)} />
        {:else}
          <div class="discussion-column">
            <ReadingPane viewKey={`${preview.session.id}/${preview.view.tab}`} positions={memory.reading}>
              <Conversation records={preview.messages} {memory} load={id => connection.detail(id)}
                onimplementation={() => send({ action: 'select_tab', data: { tab: 'implement' } })}
                onunavailable={action => send({ action: 'unavailable', data: { action } })} />
            </ReadingPane>
            {#if draftKey}
              <div class="composer-host">
                <Composer id="discussion-draft" label="Discussion draft" bind:value={memory.drafts[draftKey]} mode={preview.session.mode}
                  disabled={phase !== 'ready' || busy || preview.view.discussion_readonly}
                  hint={preview.view.discussion_readonly ? 'Finish the implementation before sending a Discussion message.' : 'Preview only. Enter inserts a new line; Send never executes work.'}
                  onsubmit={() => send({ action: 'unavailable', data: { action: 'send' } })} />
              </div>
            {/if}
          </div>
          {#if preview.view.tab === 'implement' && preview.planning}
            <PlanningPane html={preview.planning.html} session={preview.session.id} {memory}
              onimplement={() => send({ action: 'unavailable', data: { action: 'implement' } })} />
          {/if}
        {/if}
      </div>
      <BrowserTools {files} draftKey={phase === 'ready' && !busy && (inspecting || !preview.view.discussion_readonly) ? draftKey : null}
        draftLabel={draftKey ? `${preview.draft?.label} · ${preview.session.title}` : 'No editable draft in this view'}
        connected={phase === 'ready'} title={preview.session.title} note={message => feedback = message} />
      <footer class="workspace-footer">
        <span>{preview.session.title} · {preview.session.status} · Synthetic fixture</span>
        <span id="browser-status" role="status">{busy ? 'Loading view…' : feedback || 'Preview only · no daemon connected'}</span>
        <Button disabled={phase !== 'ready'} onclick={() => connection.close()}>Disconnect preview</Button>
      </footer>
    {/if}
  </div>
</main>
