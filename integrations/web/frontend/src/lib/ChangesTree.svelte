<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import Button from './Button.svelte';
  import { changeRows, compactDirectoryLabel } from './changes';
  import type { ChangesView, DirectoryView } from './protocol';
  let { changes, selected, load, onselect, disabled = false }: {
    changes: ChangesView; selected: string; disabled?: boolean;
    load: (snapshot: string, path: string, showAll: boolean) => Promise<DirectoryView>;
    onselect: (target: NonNullable<ChangesView['files'][number]['target']>) => void;
  } = $props();
  let loaded = $state<Record<string, DirectoryView>>({});
  let pending = $state<Record<string, boolean>>({});
  let errors = $state<Record<string, string>>({});
  let opened = $state(new Set<string>());
  let showAll = $state(false);
  let lastOpened = $state('');
  const initialized = new Set<string>();
  let alive = true;
  let generation = 0;
  let container: HTMLElement;
  let rows = $derived(changeRows(changes, loaded, opened, showAll, lastOpened));
  let canExpand = $derived(rows.some(row => row.hidden || row.compacted || (row.directory && compactDirectoryLabel(row.label) !== row.label)));

  // Mouse inspection keeps step navigation or the review draft focused; keyboard activation is native.
  function preserveFocus(event: PointerEvent) { if (event.button === 0) event.preventDefault(); }

  async function request(path: string, force = false) {
    if (!changes.snapshot || pending[path] || (!force && (loaded[path] || errors[path]))) return;
    const epoch = generation;
    pending[path] = true;
    errors[path] = '';
    try {
      const listing = await load(changes.snapshot, path, showAll);
      if (alive && epoch === generation) loaded[path] = listing;
    } catch (error) {
      if (alive && epoch === generation) errors[path] = error instanceof Error ? error.message : 'Directory unavailable.';
    } finally { if (alive && epoch === generation) pending[path] = false; }
  }
  function toggle(path: string) {
    opened = new Set(opened);
    if (opened.has(path)) opened.delete(path);
    else { opened.add(path); lastOpened = path; void request(path, !!errors[path]); }
  }
  function expandAll() {
    showAll = !showAll;
    generation++;
    pending = {};
    errors = {};
    opened = new Set([...opened, ...changes.ancestors, ...changes.initial_directories]);
    for (const path of new Set([...Object.keys(loaded), ...changes.initial_directories, ...(showAll ? changes.ancestors : [])])) void request(path, true);
  }
  $effect(() => {
    const current = changes;
    untrack(() => {
      const added = [...current.ancestors, ...current.initial_directories].filter(path => !initialized.has(path));
      opened = new Set([...opened, ...added]);
      added.forEach(path => initialized.add(path));
      for (const path of current.initial_directories) void request(path);
    });
  });
  $effect(() => {
    const path = selected;
    void tick().then(() => {
      const button = container?.querySelector<HTMLButtonElement>(`button[data-path="${CSS.escape(path)}"]`);
      if (button) {
        const area = container.getBoundingClientRect(), item = button.getBoundingClientRect();
        if (item.top < area.top) container.scrollTop -= area.top - item.top;
        else if (item.bottom > area.bottom) container.scrollTop += item.bottom - area.bottom;
      }
    });
  });
  onMount(() => () => { alive = false; });
</script>

<section class="changes-pane" aria-label="Changes">
  <h2>Changes</h2>
  <!-- svelte-ignore a11y_no_noninteractive_tabindex (The historical list has its own keyboard-scrollable viewport.) -->
  <div class="changes-scroll" bind:this={container} role="region" aria-label="Historical Changes" tabindex="0">
    {#if !changes.snapshot}<p class="secondary">{changes.files.length ? 'Historical tree unavailable.' : 'No changes in this view.'}</p>{/if}
    {#each rows as row (row.path)}
      <div class="change-row" style:padding-left={`${row.depth * 0.7}rem`}>
        {#if row.hidden}<span class="secondary">… {row.label}</span>
        {:else if row.directory}
          <button type="button" class="tree-button directory" title={row.path} aria-expanded={row.open} {disabled}
            onpointerdown={preserveFocus} onclick={() => toggle(row.path)}>
            <span aria-hidden="true">{row.open ? '▾' : '▸'}</span> {showAll ? row.label : compactDirectoryLabel(row.label)}/
          </button>
        {:else if row.changed?.target}
          <button type="button" class="tree-button file" data-path={row.path} aria-current={selected === row.path ? 'true' : undefined}
            title={row.path} {disabled} onpointerdown={preserveFocus} onclick={() => onselect(row.changed!.target!)}>
            <span class="change-signs" aria-label="Changed">{row.changed.added ? '+' : ''}{row.changed.removed ? '−' : ''}</span> {row.label}
          </button>
        {:else}<span class="unchanged-file secondary" title={row.path}>{row.label}</span>{/if}
      </div>
    {/each}
    {#each Object.entries(pending).filter(([, value]) => value) as [path]}<p class="secondary">Loading {path || 'root'}…</p>{/each}
    {#each Object.entries(errors).filter(([, value]) => value) as [path, error]}
      <p role="status">{path || 'Root'}: {error}</p><Button onpointerdown={preserveFocus} onclick={() => request(path, true)} {disabled}>Retry directory</Button>
    {/each}
    {#if showAll || canExpand}<Button onpointerdown={preserveFocus} onclick={expandAll} {disabled}>{showAll ? 'Compact' : 'Show all'}</Button>{/if}
  </div>
</section>
