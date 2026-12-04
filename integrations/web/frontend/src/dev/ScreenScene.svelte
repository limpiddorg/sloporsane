<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import LiveApp from '../LiveApp.svelte';
  import PermissionsDialog from '../lib/PermissionsDialog.svelte';
  import ProvidersDialog from '../lib/ProvidersDialog.svelte';
  import ModelsDialog from '../lib/ModelsDialog.svelte';
  import McpsDialog from '../lib/McpsDialog.svelte';
  import ResumeDialog from '../lib/ResumeDialog.svelte';
  import BtwDialog from '../lib/BtwDialog.svelte';
  import WorktreeDialog from '../lib/WorktreeDialog.svelte';
  import AttachmentDialog from '../lib/AttachmentDialog.svelte';
  import { emptyState, type LiveState } from '../lib/daemon';
  import type { Attachment } from '../lib/attachments';
  import waves from '../assets/ascii-waves.webp?inline';
  import { ScreenConnection } from './screens';

  let { id }: { id: string } = $props();
  let live = $state.raw(emptyState()), visible = $state(true);
  let notify: (state: LiveState) => void = () => {};
  const connection = new ScreenConnection(state => { live = state; notify(state); }, untrack(() => id));
  const close = () => visible = false;
  const text = '# Search notes\n\n- Preserve the result ordering.\n- Bound results to the requested limit.\n- Return no results for an empty query.\n\nThis pasted document stays local until you send it.\n';
  const image = waves.split(',')[1];
  const attachment: Attachment = untrack(() => id === 'attachment-image' ?
    { id: 'preview-image', kind: 'image', name: 'search-ui-reference.webp', size: atob(image).length, mime: 'image/webp', data: image } :
    { id: 'preview-text', kind: 'text', pasted: true, name: 'Pasted search notes', size: new TextEncoder().encode(text).length, text });

  onMount(() => {
    if (id !== 'queue') return;
    let disposed = false;
    // Exercise the real local queue without adding fixture state to the product.
    void tick().then(async () => {
      if (disposed) return;
      const field = document.getElementById('live-draft') as HTMLTextAreaElement;
      field.value = 'After this response, explain the empty-query edge case.';
      field.dispatchEvent(new Event('input', { bubbles: true }));
      await tick();
      if (!disposed) field.form?.requestSubmit();
    });
    return () => { disposed = true; };
  });
</script>

<LiveApp createConnection={changed => { notify = changed; return connection; }}
  initialInspection={id === 'diff' || id === 'diff-review' ? { substep: 0, diff: 0, review: id === 'diff-review' } : undefined} />
{#if visible && live.connected}
  {#if id === 'permissions'}<PermissionsDialog {connection} info={live.info} onclose={close} />
  {:else if id === 'providers' || id === 'provider-auth'}<ProvidersDialog {connection} initialAuth={live.providerAuth} onclose={close} onselected={close} />
  {:else if id.startsWith('models')}<ModelsDialog {connection} info={live.info} onclose={close} />
  {:else if id === 'mcps' || id === 'mcp-auth'}<McpsDialog {connection} initialAuth={live.mcpAuth} onclose={close} />
  {:else if id === 'resume'}<ResumeDialog {connection} sessions={live.sessions} workspace={live.info.workspace} onclose={close}
    navigate={async sessionId => { await connection.request('session.attach', { sessionId }); return true; }} />
  {:else if id === 'btw'}<BtwDialog {connection} {live} branchId="btw-1" onclose={close} />
  {:else if id === 'worktrees'}<WorktreeDialog {connection} info={live.info} mode="slop" onclose={close} />
  {:else if id.startsWith('attachment-')}<AttachmentDialog {attachment} onclose={close} />{/if}
{/if}
