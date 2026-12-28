<script lang="ts">
  import { onDestroy } from 'svelte';
  import Button from './Button.svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  import FileChanges from './FileChanges.svelte';
  import { changeFiles, projectedEdit } from './activity';
  import Disclosure from './ui/Disclosure.svelte';
  import Icon from './ui/Icon.svelte';
  import { confirmAction } from './ui/confirmation.svelte';
  import type { Payload } from './daemon';
  let { permission, workspace = '', ready, onreply }: {
    permission: Payload; workspace?: string; ready: boolean;
    onreply: (permissionId: string, decision: 'yes' | 'no' | 'always') => Promise<unknown>;
  } = $props();
  let details = $derived(permission.details ?? {});
  let args = $derived(permission.arguments ?? details.arguments ?? {});
  let files = $derived(changeFiles(permission.tool, args, details));
  let directory = $derived(details.working_directory ?? permission.working_directory ?? args.workdir ?? workspace);
  let path = $derived(details.filepath ?? args.filePath ?? '');
  let fileLabel = $derived(directory && path.startsWith(directory + '/') ? path.slice(directory.length + 1) : path);
  let editing = $derived(permission.permission === 'edit');
  let deletingFlow = $derived(permission.tool === 'delete_flow');
  let scopes = $derived<string[]>(!deletingFlow && Array.isArray(permission.always) ? permission.always.filter((scope: unknown) => typeof scope === 'string') : []);
  let allEdits = $derived(editing && scopes.includes('*'));
  let title = $derived(deletingFlow ? details.title || 'Delete flow?' :
    editing ? permission.tool === 'write' && details.exists === false ? 'Create file?' : 'Allow file changes?' : `Allow ${permission.tool}?`);
  let scopeText = $derived(allEdits ? 'Allow further file edits, not just this file. Shell commands and access outside the workspace require separate permissions.' :
    `Remember approval for these ${permission.permission === 'bash' ? 'shell command' : permission.permission === 'external_directory' ? 'directory' : permission.permission === 'mcp' ? 'MCP tool' : 'permission'} scopes:`);
  const lifetime = 'Remembered approvals reset when the workspace, implementation phase or permission policy changes. Read-only restrictions still apply.';
  let disposed = false;
  onDestroy(() => disposed = true);
  async function remember() {
    const id = permission.permissionId;
    const message = `${scopeText}${allEdits ? '' : '\n' + scopes.join('\n')}\n\n${lifetime}`;
    if (await confirmAction(message, 'approve') && !disposed && ready && permission.permissionId === id) await onreply(id, 'always');
  }
</script>
<section class="live-permission permission-card" aria-label="Permission requested">
  <header><h2>{title}</h2><span class="secondary">{permission.tool}</span></header>
  <div class="permission-body">
    {#if path && (!files.length || !editing)}<p class="permission-path" title={path}>{fileLabel}</p>{/if}
    {#if args.explanation}<p class="permission-explanation">{args.explanation}</p>{/if}
    {#if deletingFlow}
      <p class="secondary permission-directory">{[args.flowId, details.workspace].filter(Boolean).join(' · ')}</p>
      <p class="permission-explanation">{details.consequences || permission.patterns?.join(' ')}</p>
    {:else if directory}<p class="secondary permission-directory">Working directory: <span>{directory}</span></p>{/if}
    {#if typeof args.command === 'string'}<CodeBlock code={args.command} label="Command" />{/if}
    {#if permission.permission === 'flow' && typeof args.request === 'string'}
      <CodeBlock code={args.request} label="Flow task" />
    {/if}
    {#if files.length}<FileChanges {files} />
    {:else if typeof details.diff === 'string'}<CodeBlock code={details.diff} label="Proposed changes" diff />{/if}
    {#if !projectedEdit(permission.tool, args)}
      <Disclosure title="Technical details"><CodeBlock code={JSON.stringify(permission.arguments ?? permission.details ?? {}, null, 2)} label="Request details" /></Disclosure>
    {/if}
    {#if scopes.length}<div class="permission-scope">
      <p>{scopeText}</p>
      {#if !allEdits}<ul>{#each scopes as scope}<li><code>{scope}</code></li>{/each}</ul>{/if}
      <p class="secondary">{lifetime}</p>
    </div>{/if}
  </div>
  <div class="actions">
    {#if !deletingFlow}<Button class="approve" disabled={!ready} onclick={() => onreply(permission.permissionId, 'yes')}>Allow once</Button>{/if}
    <Button class="reject" disabled={!ready} onclick={() => onreply(permission.permissionId, 'no')}>Deny and cancel</Button>
    {#if scopes.length}<Button class="approve" disabled={!ready} onclick={remember}>{allEdits ? 'Allow further file edits…' : 'Remember approval…'}</Button>{/if}
    {#if deletingFlow}
      <button type="button" class="icon-control trash" aria-label="Delete flow" title="Delete flow" disabled={!ready}
        onclick={() => onreply(permission.permissionId, 'yes')}><Icon name="trash" /></button>
    {/if}
  </div>
</section>
<style>
  .permission-card { min-width: 0; min-height: 0; grid-template-rows: auto minmax(0, 1fr) auto; overflow: hidden; }
  header { display: flex; align-items: baseline; gap: var(--space-3); }
  h2 { overflow-wrap: anywhere; font-size: var(--text-subsection); line-height: var(--leading-subsection); font-weight: var(--font-weight-medium); }
  .permission-body { min-width: 0; min-height: 0; overflow: auto; overscroll-behavior: contain; }
  .permission-body > * + * { margin-top: var(--space-4); }
  .permission-path { font-family: var(--font-code); font-size: var(--text-code); overflow-wrap: anywhere; }
  .permission-explanation { overflow-wrap: anywhere; font-size: var(--text-body); line-height: var(--leading-body); }
  .permission-directory { overflow-wrap: anywhere; }
  .permission-directory span { font-family: var(--font-code); }
  .permission-body :global(.ds-code pre) { max-height: 240px; }
  .permission-scope { font-size: var(--text-description); line-height: var(--leading-description); }
  .permission-scope > * + * { margin-top: var(--space-3); }
  ul { padding-left: var(--space-6); }
  li { overflow-wrap: anywhere; }
</style>
