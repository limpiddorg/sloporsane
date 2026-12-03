<script lang="ts">
  import CodeBlock from './ui/CodeBlock.svelte';
  import SafeContent from './SafeContent.svelte';
  import { renderMarkdown } from './markdown';
  import type { Payload } from './daemon';
  let { tool, args = {}, result }: { tool: string; args?: Payload; result?: Payload } = $props();
  let metadata = $derived(result?.metadata ?? {});
  let display = $derived(metadata.display);
  let output = $derived(typeof result?.output === 'string' ? result.output : JSON.stringify(result?.output ?? '', null, 2));
</script>
{#each metadata.permissions ?? [] as permission}
  <p class:refused={['no', 'ai_refused'].includes(permission.decision)}>{permission.decision}
    {#if typeof permission.confidence === 'number'} · Recorded AI score: {(permission.confidence * 100).toLocaleString(undefined, { maximumFractionDigits: 2 })}%{/if}</p>
{/each}
{#if ['bash', 'wait'].includes(tool)}
  <CodeBlock label="Command" code={args.command ?? ''} path="command.sh" />
  <p class="secondary">{args.workdir ?? ''} · Timeout: {args.timeout ?? (tool === 'wait' ? 3600000 : 120000)} ms</p>
  {#if result}<p class:refused={metadata.timedOut || (metadata.exit != null && metadata.exit !== 0)}>{metadata.timedOut ? 'Timed out' : `Exit code: ${metadata.exit ?? 'unknown'}`}</p>{/if}
{:else if ['grep', 'glob'].includes(tool)}<p>{args.path || '.'} · Pattern: <code>{args.pattern}</code></p>
{:else if tool === 'skill'}<p>Skill: {args.name}</p><pre>{args.input ?? ''}</pre>
{:else if !['write', 'edit', 'apply_patch', 'read'].includes(tool)}<CodeBlock label="Arguments" code={JSON.stringify(args, null, 2)} />{/if}
{#if !result}<p class="secondary">No recorded result yet.</p>
{:else if result.isError}<p class="refused">{metadata.permissions?.some((item: Payload) => item.decision === 'ai_refused') ? 'Action not executed: refused or unavailable AI verification.' : output}</p>
{:else if tool === 'write' && typeof args.content === 'string'}<CodeBlock label={metadata.filepath || args.filePath || 'Written file'} path={metadata.filepath || args.filePath} code={args.content} />
{:else if tool === 'read' && display?.type === 'file'}<CodeBlock label={display.path} path={display.path} code={display.text ?? ''} /><p class="secondary">Lines {display.lineStart}–{display.lineEnd} · {display.totalLines} total</p>
{:else if tool === 'read' && display?.type === 'directory'}<CodeBlock label={display.path} code={(display.entries ?? []).join('\n')} /><p>{display.totalEntries} entries</p>
{:else if tool === 'apply_patch' && metadata.files}
  {#each metadata.files as file}<CodeBlock label={file.filePath} code={file.patch ?? ''} path="change.diff" diff />{/each}
{:else if tool === 'edit' && metadata.diff}<CodeBlock label={metadata.filepath || args.filePath || 'Recorded diff'} code={metadata.diff} path="change.diff" diff />
{:else if tool === 'webfetch' && (args.format ?? 'markdown') === 'markdown'}<p>{metadata.url || args.url}</p><SafeContent html={renderMarkdown(output)} />
{:else}<CodeBlock label="Result" code={['bash', 'wait'].includes(tool) && metadata.exit != null ? output.replace(/\n\n<shell_metadata>[\s\S]*?<\/shell_metadata>$/, '') : output} path={tool === 'webfetch' && args.format === 'html' ? 'page.html' : ''} />{/if}
{#if metadata.truncated}<p>Output truncated{metadata.outputPath ? ` · Full output: ${metadata.outputPath}` : ''}</p>{/if}
{#each result?.attachments ?? [] as attachment}<p class="secondary">Attachment · {attachment.mime}</p>{/each}
<style>.refused { color: var(--color-error); } pre { white-space: pre-wrap; overflow-wrap: anywhere; }</style>
