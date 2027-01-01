<script lang="ts">
  import CodeBlock from './ui/CodeBlock.svelte';
  import FileChanges from './FileChanges.svelte';
  import SafeContent from './SafeContent.svelte';
  import { renderMarkdown } from './markdown';
  import { changeFiles, memoryDiffs, projectedEdit, shellTools, score, type ChangeFile } from './activity';
  import type { Payload } from './daemon';
  let { tool, args = {}, result, argumentsOnly = false, file }: {
    tool: string; args?: Payload; result?: Payload; argumentsOnly?: boolean; file?: ChangeFile;
  } = $props();
  let metadata = $derived(result?.metadata ?? {});
  let display = $derived(metadata.display);
  let changes = $derived(argumentsOnly ? [] : memoryDiffs(tool, result));
  let output = $derived(typeof result?.output === 'string' ? result.output : JSON.stringify(result?.output ?? '', null, 2));
  let refusal = $derived(metadata.permissions?.findLast((item: Payload) => item.decision === 'ai_refused'));
</script>
{#if changes.length}
  {#each changes as { title, diff }}
    <CodeBlock label={`Update · ${title}`} code={diff} diff copyable={false} />
  {/each}
{:else if shellTools.includes(tool)}
  <CodeBlock label="Command" code={args.command ?? ''} path="command.sh" />
  <p class="secondary">{#if args.workdir}{args.workdir} · {/if}Timeout: {args.timeout ?? (tool === 'wait' ? 3600000 : 120000)} ms</p>
  {#if tool === 'bash_prompt' && args.inputs}<CodeBlock label="Inputs" code={JSON.stringify(args.inputs, null, 2)} />{/if}
  {#if result && !result.isError && !metadata.background_job}<p class:accepted={!metadata.timedOut && metadata.exit === 0} class:refused={metadata.timedOut || (metadata.exit != null && metadata.exit !== 0)}>{metadata.timedOut ? 'Timed out' : `Exit code: ${metadata.exit ?? 'unknown'}`}</p>{/if}
{:else if ['grep', 'glob'].includes(tool)}<p>{args.path || '.'} · Pattern: <code>{args.pattern}</code></p>
{:else if tool === 'skill'}<p>Skill: <span class="skill-name">{args.name}</span></p><pre>{args.input ?? ''}</pre>
{:else if argumentsOnly && projectedEdit(tool, args)}
  {@const files = changeFiles(tool, args, { files: metadata.proposedFiles })}
  {#if files.length}<FileChanges {files} />{:else}<p>{args.filePath || 'No file details recorded.'}</p>{/if}
{:else if argumentsOnly || !['write', 'edit', 'apply_patch', 'read'].includes(tool)}<CodeBlock label="Arguments" code={JSON.stringify(args, null, 2)} />{/if}
{#if !argumentsOnly && !changes.length}
{#if file}<FileChanges files={[file]} />{/if}
{#if !result}<p class="secondary">No recorded result yet.</p>
{:else if result.isError}<p class="refused">{refusal ? score(refusal.confidence) ? 'Action not executed: refused by AI verification.' : 'Action not executed: AI verification unavailable.' : output}</p>
{:else if tool === 'write' && typeof args.content === 'string'}<CodeBlock label={metadata.filepath || args.filePath || 'Written file'} path={metadata.filepath || args.filePath} code={args.content} />
{:else if tool === 'read' && display?.type === 'file'}
  {#if display.notice}<p class="secondary">{display.notice}</p>{/if}
  {#if display.outline === true}
    <CodeBlock label={display.path} code={display.text ?? ''} />
  {:else}
    {#each display.sections ?? [display] as section}
      <CodeBlock label={display.path} path={display.path} code={section.text ?? ''} />
      <p class="secondary">Lines {section.lineStart}–{section.lineEnd} · {display.totalLines} total</p>
    {/each}
  {/if}
{:else if tool === 'read' && display?.type === 'directory'}<CodeBlock label={display.path} code={(display.entries ?? []).join('\n')} /><p>{display.totalEntries} entries</p>
{:else if !file && tool === 'edit' && metadata.diff}<CodeBlock label={metadata.filepath || args.filePath || 'Recorded diff'} code={metadata.diff} path="change.diff" diff />
{:else if tool === 'webfetch' && (args.format ?? 'markdown') === 'markdown'}<p>{metadata.url || args.url}</p><SafeContent html={renderMarkdown(output)} />
{:else if !file}<CodeBlock label="Result" code={shellTools.includes(tool) && metadata.exit != null ? output.replace(/\n\n<shell_metadata>[\s\S]*?<\/shell_metadata>$/, '') : output} path={tool === 'webfetch' && args.format === 'html' ? 'page.html' : ''} />{/if}
{#if metadata.truncated && !(tool === 'read' && display?.outline === true)}<p>Output truncated{metadata.outputPath ? ` · Full output: ${metadata.outputPath}` : ''}</p>{/if}
{#each result?.attachments ?? [] as attachment}<p class="secondary">Attachment · {attachment.mime}</p>{/each}
{/if}
<style>.accepted { color: var(--color-success); } .refused { color: var(--color-error); background: var(--color-on-accent); } pre { white-space: pre-wrap; overflow-wrap: anywhere; }</style>
