<script lang="ts">
  import { commandHelp } from './commands';
  import type { Payload } from './daemon';

  let { name, skill, descriptionId }: { name: string; skill?: Payload; descriptionId: string } = $props();
  let descriptions = $derived(skill?.['argument-descriptions'] ?? {});
  let described = $derived(Object.keys(descriptions));
  let example = $derived(skill?.metadata?.example);
</script>

<div class="command-help" aria-label="Command details" role="region">
  <div class="heading">
    <strong class={skill ? 'skill-name' : 'command-name'}>{name}</strong>
    {#if skill?.license}<span class="secondary license">{skill.license}</span>{/if}
    <span class="secondary">{skill ? skill.source : 'Command'}</span>
  </div>
  <p id={descriptionId}>{skill?.description ?? commandHelp[name]}</p>
  {#if skill}
    {#if skill.compatibility}<div class="secondary">{skill.compatibility}</div>{/if}
    {#if described.length}
      <div>
        <p class="secondary">Arguments</p>
        <ol>{#each new Set<string>([...(skill.arguments ?? []), ...described]) as arg}<li><strong>{arg}</strong> {descriptions[arg] ?? ''}</li>{/each}</ol>
      </div>
    {/if}
    {#if skill['argument-hint'] || example}
      <div class="usage">
        <p class="secondary">{example ? 'Example' : 'Usage'}</p>
        <div class="sample"><span class="skill-name">/{name}</span> {example || skill['argument-hint']}</div>
      </div>
    {/if}
    {#each ['scripts', 'references', 'assets'] as category}
      {#if skill[category]?.length || skill[category + '_error']}
        <details><summary>{category}</summary><pre>{skill[category + '_error'] || skill[category].join('\n')}</pre></details>
      {/if}
    {/each}
    {#if skill.metadata && Object.keys(skill.metadata).length}<details><summary>Metadata</summary><pre>{JSON.stringify(skill.metadata, null, 2)}</pre></details>{/if}
  {/if}
</div>

<style>
  .command-help { min-width: 0; min-height: 0; max-height: var(--list-height); overflow: auto; overscroll-behavior: contain; overflow-wrap: anywhere;
    display: flex; flex-direction: column; gap: var(--space-4); padding: var(--space-3) var(--space-5);
    border-left: var(--border-width) solid var(--border-default); font-size: var(--text-control); line-height: var(--leading-control); }
  .heading { display: flex; gap: var(--space-3); align-items: baseline; justify-content: space-between; font-size: var(--text-subsection); }
  .license { margin-right: auto; }
  .heading .secondary:last-child { text-transform: capitalize; }
  ol { margin: var(--space-2) 0 0; padding-left: var(--space-5); color: var(--color-text-secondary); }
  li strong { color: var(--color-text-primary); margin-right: var(--space-2); }
  .usage { margin-top: auto; }
  .sample { padding: var(--space-3); margin-top: var(--space-2); border-radius: var(--radius-sm); background: var(--color-inspection); white-space: pre-wrap; }
  summary { cursor: pointer; color: var(--color-text-secondary); }
  pre { white-space: pre-wrap; }
  @container commands (max-width: 499px) {
    .command-help { grid-column: 1 / -1; max-height: 148px; border-left: 0; border-top: var(--border-width) solid var(--border-default); }
  }
</style>
