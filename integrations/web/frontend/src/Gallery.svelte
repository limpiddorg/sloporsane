<script lang="ts">
  import Button from './lib/Button.svelte';
  import SessionRow from './lib/SessionRow.svelte';
  import Drawer from './lib/Drawer.svelte';
  import Composer from './lib/Composer.svelte';
  import Notice from './lib/Notice.svelte';
  import Pane from './lib/Pane.svelte';
  import PaneGroup from './lib/PaneGroup.svelte';
  import Conversation from './lib/Conversation.svelte';
  import PlanningPane from './lib/PlanningPane.svelte';
  import ReadingPane from './lib/ReadingPane.svelte';
  import ImplementationGallery from './lib/ImplementationGallery.svelte';
  import { WorkspaceMemory } from './lib/workspace-memory.svelte';
  import examples from 'virtual:sos-gallery';

  const memory = new WorkspaceMemory();
  for (const item of examples) memory.seed(item.state);
  let fixtureIndex = $state(0);
  let example = $derived(examples[fixtureIndex]);

  let selected = $state(0);
  let pressed = $state(false);
  let draft = $state('Explain the change before implementing.');
  let feedback = $state('');
  let error = $state('');
</script>

<main class="workbench">
  <header>
    <div><h1>SOS · Component workbench</h1><p class="secondary">Native DOM foundations · synthetic examples · no backend</p></div>
    <nav aria-label="Workbench sections"><a href="#controls">Controls</a><a href="#editing">Editing</a><a href="#states">States</a></nav>
  </header>

  <PaneGroup layout="sidebar">
    <Pane id="sessions" title="Sessions" heading="sessions">
      <nav aria-label="Sample session rows">
        <SessionRow title="Plan the search experience" mode="sane" status="Idle" selected={selected === 0} onclick={() => selected = 0} />
        <SessionRow title="Improve search results" mode="sane" status="Running" selected={selected === 1} onclick={() => selected = 1} />
        <SessionRow title="Slop · Long conversation with an intentionally long title" mode="slop" status="Needs attention" selected={selected === 2} onclick={() => selected = 2} />
        <SessionRow title="Unavailable session" mode="sane" status="Idle" disabled />
      </nav>
      <p class="secondary">Selection is local to this example. Status labels are fixed.</p>
    </Pane>
    <Pane id="controls" title="Controls and visual roles">
      <div class="stack">
        <p class="prose">A compact workspace, not a terminal grid. Blue selection and turquoise keyboard focus have different meanings.</p>
        <div class="controls">
          <Button id="primary-control" variant="primary" onclick={() => feedback = 'Preview only: no action was executed.'}>Preview action</Button>
          <Button id="toggle-control" aria-pressed={pressed} onclick={() => pressed = !pressed}>Toggle selection</Button>
          <Button disabled>Unavailable action</Button>
          <Button loading>Loading sample…</Button>
          <Button variant="sane">Sane</Button><Button variant="slop">Slop</Button>
        </div>
        <p class="secondary">Disabled and loading actions cannot execute. Mode colors identify Sane and Slop, not outcome.</p>
        <div class="role-samples"><span class="diff-added">+ Added line</span><span class="diff-removed">- Removed line</span></div>
        <Notice title="Preview only">These are production primitives, not connected session workflows. Running labels depict synthetic activity.</Notice>
        {#if feedback}<Notice title={feedback} />{/if}
      </div>
    </Pane>
  </PaneGroup>

  <section id="editing" class="stack" aria-labelledby="editing-heading">
    <h2 id="editing-heading">Editing and progressive detail</h2>
    <PaneGroup layout="split">
      <Pane id="draft" title="Composer">
        <div class="stack">
          <Composer id="gallery-draft" label="Discussion draft" bind:value={draft} {error}
            onsubmit={() => error = 'Preview only: message not sent. Your draft is unchanged.'} />
          <Button onclick={() => error = ''} disabled={!error}>Clear feedback</Button>
          <p class="secondary">Pointer disclosure retains draft focus. Tab and Enter still reach and open each drawer.</p>
        </div>
      </Pane>
      <Pane id="details" title="Drawers">
        <Drawer id="activity" title="Activity">
          <p>Details mount only while this drawer is open. No tool or command runs.</p>
          <pre><code>python -m unittest tests.test_search</code></pre>
        </Drawer>
        <Drawer id="objective" title="Objective plan · updated" tone="sane">
          <p>A plan belongs beneath its completed turn. It does not create a permanent Discussion pane.</p>
        </Drawer>
        <Drawer id="loading-details" title="Loading detail sample" loading />
        <Drawer id="failed-details" title="Unavailable detail sample" error="Details unavailable in this example." />
      </Pane>
    </PaneGroup>
  </section>

  <section id="states" class="stack" aria-labelledby="states-heading">
    <h2 id="states-heading">Explicit states</h2>
    <PaneGroup layout="split">
      <Pane id="notices" title="Feedback">
        <div class="stack">
          <Notice tone="success" title="Technical checks finished">This visual example does not grant human validation.</Notice>
          <Notice tone="attention" title="Needs attention">Historical views remain read-only.</Notice>
          <Notice tone="error" title="Preview disconnected">Draft persistence and automatic reconnection are not provided.</Notice>
        </div>
      </Pane>
      <Pane id="unavailable" title="Unavailable composer">
        <Composer id="disabled-draft" label="Historical draft" value="Historical content remains inspectable." disabled
          hint="Sending is unavailable while inspecting history." />
      </Pane>
    </PaneGroup>
    <Pane id="busy" title="Busy composer">
      <Composer id="busy-draft" label="Next draft" busy hint="Editing remains available. Sending another message is unavailable." />
    </Pane>
  </section>
  <section id="conversation-examples" class="stack" aria-labelledby="conversation-examples-heading">
    <h2 id="conversation-examples-heading">Fixture conversation components</h2>
    <div class="controls">
      {#each examples as item, index}
        <Button aria-pressed={fixtureIndex === index} onclick={() => fixtureIndex = index}>{item.state.session.title}</Button>
      {/each}
    </div>
    <div class="fixture-example">
      <div class="discussion-column">
        <ReadingPane viewKey={example.state.session.id} positions={memory.reading}>
          <Conversation records={example.state.messages} {memory} load={async id => example.details[id]}
            onimplementation={() => feedback = 'Open /native/ to navigate the existing implementation.'}
            onunavailable={() => feedback = 'Preview only: no action was executed.'} />
        </ReadingPane>
        {#if example.state.draft}
          <div class="composer-host"><Composer id="fixture-draft" label="Fixture discussion draft"
            bind:value={memory.drafts[example.state.draft.key]} mode={example.state.session.mode}
            onsubmit={() => feedback = 'Preview only: draft unchanged.'} /></div>
        {/if}
      </div>
      {#if example.state.planning}<PlanningPane html={example.state.planning.html} session={example.state.session.id} {memory}
        onimplement={() => feedback = 'Preview only: construction is unavailable.'} />{/if}
    </div>
  </section>
  <ImplementationGallery />
  <footer class="secondary">System fonts · local assets · no shadows or gradients · reduced-motion aware. Synthetic snapshots only.</footer>
</main>
