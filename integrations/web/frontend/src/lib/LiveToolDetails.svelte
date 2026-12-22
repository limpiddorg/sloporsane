<script lang="ts">
  import CodeBlock from './ui/CodeBlock.svelte';
  import SafeContent from './SafeContent.svelte';
  import { renderMarkdown } from './markdown';
  import { shellTools, score } from './activity';
  import type { Payload } from './daemon';
  let { tool, args = {}, result, argumentsOnly = false }: { tool: string; args?: Payload; result?: Payload; argumentsOnly?: boolean } = $props();
  let metadata = $derived(result?.metadata ?? {});
  let display = $derived(metadata.display);
  let output = $derived(typeof result?.output === 'string' ? result.output : JSON.stringify(result?.output ?? '', null, 2));
  let refusal = $derived(metadata.permissions?.findLast((item: Payload) => item.decision === 'ai_refused'));
</script>
{#if shellTools.includes(tool)}
  <CodeBlock label="Command" code={args.command ?? ''} path="command.sh" />
  <p class="secondary">{#if args.workdir}{args.workdir} · {/if}Timeout: {args.timeout ?? (tool === 'wait' ? 3600000 : 120000)} ms</p>
  {#if tool === 'bash_prompt' && args.inputs}<CodeBlock label="Inputs" code={JSON.stringify(args.inputs, null, 2)} />{/if}
  {#if result && !result.isError && !metadata.background_job}<p class:accepted={!metadata.timedOut && metadata.exit === 0} class:refused={metadata.timedOut || (metadata.exit != null && metadata.exit !== 0)}>{metadata.timedOut ? 'Timed out' : `Exit code: ${metadata.exit ?? 'unknown'}`}</p>{/if}
{:else if ['grep', 'glob'].includes(tool)}<p>{args.path || '.'} · Pattern: <code>{args.pattern}</code></p>
{:else if tool === 'skill'}<p>Skill: <span class="skill-name">{args.name}</span></p><pre>{args.input ?? ''}</pre>
{:else if argumentsOnly || !['write', 'edit', 'apply_patch', 'read'].includes(tool)}<CodeBlock label="Arguments" code={JSON.stringify(args, null, 2)} />{/if}
{#if !argumentsOnly}
{#if !result}<p class="secondary">No recorded result yet.</p>
{:else if result.isError}<p class="refused">{refusal ? score(refusal.confidence) ? 'Action not executed: refused by AI verification.' : 'Action not executed: AI verification unavailable.' : output}</p>
{:else if tool === 'write' && typeof args.content === 'string'}<CodeBlock label={metadata.filepath || args.filePath || 'Written file'} path={metadata.filepath || args.filePath} code={args.content} />
{:else if tool === 'read' && display?.type === 'file'}
  {#if display.notice}<p class="secondary">{display.notice}</p>{/if}
  <CodeBlock label={display.path} path={display.outline === true ? '' : display.path} code={display.text ?? ''} />
  {#if display.outline !== true}<p class="secondary">Lines {display.lineStart}–{display.lineEnd} · {display.totalLines} total</p>{/if}
{:else if tool === 'read' && display?.type === 'directory'}<CodeBlock label={display.path} code={(display.entries ?? []).join('\n')} /><p>{display.totalEntries} entries</p>
{:else if tool === 'apply_patch' && metadata.files}
  {#each metadata.files as file}<CodeBlock label={file.filePath} code={file.patch ?? ''} path="change.diff" diff />{/each}
{:else if tool === 'edit' && metadata.diff}<CodeBlock label={metadata.filepath || args.filePath || 'Recorded diff'} code={metadata.diff} path="change.diff" diff />
{:else if tool === 'webfetch' && (args.format ?? 'markdown') === 'markdown'}<p>{metadata.url || args.url}</p><SafeContent html={renderMarkdown(output)} />
{:else}<CodeBlock label="Result" code={shellTools.includes(tool) && metadata.exit != null ? output.replace(/\n\n<shell_metadata>[\s\S]*?<\/shell_metadata>$/, '') : output} path={tool === 'webfetch' && args.format === 'html' ? 'page.html' : ''} />{/if}
{#if metadata.truncated && !(tool === 'read' && display?.outline === true)}<p>Output truncated{metadata.outputPath ? ` · Full output: ${metadata.outputPath}` : ''}</p>{/if}
{#each result?.attachments ?? [] as attachment}<p class="secondary">Attachment · {attachment.mime}</p>{/each}
{/if}
<style>.accepted { color: var(--color-success); } .refused { color: var(--color-error); } pre { white-space: pre-wrap; overflow-wrap: anywhere; }</style>
