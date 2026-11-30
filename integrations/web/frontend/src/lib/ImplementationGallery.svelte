<script lang="ts">
  import { implementations } from 'virtual:sos-gallery';
  import Button from './Button.svelte';
  import ImplementationWorkspace from './ImplementationWorkspace.svelte';
  import { WorkspaceMemory } from './workspace-memory.svelte';
  const memory = new WorkspaceMemory();
  for (const item of implementations) memory.seed(item.state);
  let index = $state(0);
  let example = $derived(implementations[index]);
  let feedback = $state('Select a fixture snapshot. Open /native/ for controller-backed navigation.');
</script>

<section class="stack" id="implementation-examples" aria-labelledby="implementation-examples-heading">
  <h2 id="implementation-examples-heading">Fixture Implement components</h2>
  <div class="controls">{#each implementations as item, i}<Button aria-pressed={i === index} onclick={() => index = i}>{item.title}</Button>{/each}</div>
  <p role="status" class="secondary">{feedback}</p>
  <div class="fixture-implementation">
    {#key example.title}
      {#if example.state.implementation}
        <ImplementationWorkspace preview={example.state} implementation={example.state.implementation} {memory}
          onfeedback={message => feedback = message}
          onaction={() => feedback = 'Snapshot gallery only. Open /native/ to navigate; execution remains unavailable.'}
          loadDetail={async id => example.details[id] ?? []}
          loadDirectory={async (_snapshot, path, all) => example.directories[`${path}/${all}`]}
          loadSyntax={async key => example.syntax[key]} />
      {/if}
    {/key}
  </div>
</section>
