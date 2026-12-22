<script lang="ts">
  import CodeBlock from './ui/CodeBlock.svelte';
  import { changePath, type ChangeFile } from './activity';
  let { files }: { files: ChangeFile[] } = $props();
  const operations: Record<string, string> = { add: 'Add', update: 'Update', delete: 'Delete', move: 'Move' };
</script>

{#each files as file}
  {@const target = changePath(file)}
  {@const path = file.movePath && file.movePath !== file.filePath ? `${file.filePath} → ${target}` : target}
  {@const label = file.type ? `${operations[file.type] ?? file.type} · ${path}` : path}
  {#if file.patch}<CodeBlock {label} code={file.patch} path="change.diff" diff />
  {:else}<p><code>{label}</code></p>{/if}
{/each}

<style>code { overflow-wrap: anywhere; }</style>
