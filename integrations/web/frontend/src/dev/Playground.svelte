<script lang="ts">
  import { onMount, tick } from 'svelte';
  import Button from '../lib/Button.svelte';
  import ModePicker from '../lib/ModePicker.svelte';
  import Composer from '../lib/Composer.svelte';
  import Notice from '../lib/Notice.svelte';
  import Buoy from '../lib/Buoy.svelte';
  import AgentStatus from '../lib/ui/AgentStatus.svelte';
  import Badge from '../lib/ui/Badge.svelte';
  import Choice from '../lib/ui/Choice.svelte';
  import CodeBlock from '../lib/ui/CodeBlock.svelte';
  import Disclosure from '../lib/ui/Disclosure.svelte';
  import Field from '../lib/ui/Field.svelte';
  import Icon from '../lib/ui/Icon.svelte';
  import Popover from '../lib/ui/Popover.svelte';
  import Select from '../lib/ui/Select.svelte';
  import Slider from '../lib/ui/Slider.svelte';
  import Tabs from '../lib/ui/Tabs.svelte';
  import Toast from '../lib/ui/Toast.svelte';
  import Tooltip from '../lib/ui/Tooltip.svelte';
  import ResizablePanel from '../lib/ui/ResizablePanel.svelte';
  import Sidebar from '../lib/ui/Sidebar.svelte';
  import TaskProgress from '../lib/ui/TaskProgress.svelte';
  import ConfirmDialog from '../lib/ui/ConfirmDialog.svelte';
  import { confirmAction } from '../lib/ui/confirmation.svelte';
  import { appear, reveal, resize } from '../lib/ui/motion';
  import foundations from '../tokens.css?raw';
  import motion from '../motion.css?raw';
  import './playground.css';

  const names = [...new Set([...`${foundations}\n${motion}`.matchAll(/(--[\w-]+)\s*:/g)].map(match => match[1]))].filter(name => !name.startsWith('--sos-'));
  let defaults = $state<Record<string, string>>({}), changes = $state<Record<string, string>>({}), search = $state('');
  let active = $state(true), reduced = $state(false), enabled = $state(true), loops = $state(true);
  let speed = $state(1), distance = $state(1), intensity = $state(1);
  let visible = $state(true), expanded = $state(false), extra = $state(false), toast = $state(false), tab = $state('controls');
  let direction = $state('down'), mode = $state<'sane' | 'slop'>('sane'), draft = $state(''), selection = $state('first'), result = $state('');
  let exported = $state('');
  let collapsed = $state(false);
  const effects = ['reveal', 'resize', 'agent-dot', 'agent-sweep', 'message', 'modal', 'sidebar', 'status', 'toast'];
  onMount(() => { const style = getComputedStyle(document.documentElement); defaults = Object.fromEntries(names.map(name => [name, style.getPropertyValue(name).trim()]));
    return () => { for (const name of names) document.documentElement.style.removeProperty(name); delete document.documentElement.dataset.reducedMotion; }; });
  function update(name: string, value: string) { changes = { ...changes, [name]: value }; document.documentElement.style.setProperty(name, value); }
  function reset(name?: string) {
    if (name) { document.documentElement.style.removeProperty(name); const next = { ...changes }; delete next[name]; changes = next; }
    else { for (const key of names) document.documentElement.style.removeProperty(key); changes = {}; enabled = loops = true; reduced = false; speed = distance = intensity = 1; delete document.documentElement.dataset.reducedMotion; }
  }
  async function replay() { visible = false; await tick(); requestAnimationFrame(() => visible = true); }
  function exportCSS() { exported = `:root {\n${Object.entries(changes).map(([name, value]) => `  ${name}: ${value};`).join('\n')}\n}\n`; }
</script>
<svelte:head><title>SOS · Design system playground</title></svelte:head>
<ConfirmDialog />
<main class="playground">
  <header><div><h1>Design system</h1><p class="secondary">Development only. Production components and tokens, no daemon connection.</p><a href="/__screens">Screen gallery</a></div><Badge>Development</Badge></header>
  <section class="playground-settings" aria-label="Motion settings">
    <div class="controls"><Choice kind="switch" label="Motion enabled" bind:checked={enabled} onchange={value => update('--motion-enabled', value ? '1' : '0')} />
      <Choice kind="switch" label="Loop animations" bind:checked={loops} onchange={value => update('--motion-loop-enabled', value ? '1' : '0')} />
      <Choice kind="switch" label="Simulate reduced motion" bind:checked={reduced} onchange={value => document.documentElement.dataset.reducedMotion = String(value)} />
      <Button onclick={replay}>Replay</Button><Button onclick={() => reset()}>Reset all</Button><Button onclick={exportCSS}>Export CSS</Button></div>
    <div class="playground-grid"><Slider label="Duration multiplier" min={0} max={3} step={0.1} bind:value={speed} oninput={value => update('--motion-duration-multiplier', String(value))} />
      <Slider label="Distance multiplier" min={0} max={3} step={0.1} bind:value={distance} oninput={value => update('--motion-distance-multiplier', String(value))} />
      <Slider label="Intensity multiplier" min={0} max={1} step={0.1} bind:value={intensity} oninput={value => update('--motion-intensity-multiplier', String(value))} /></div>
    <div class="controls">{#each effects as effect}<Choice label={effect} checked={(changes[`--${effect}-enabled`] ?? defaults[`--${effect}-enabled`]) !== '0'} onchange={value => update(`--${effect}-enabled`, value ? '1' : '0')} />{/each}</div>
    {#if exported}<CodeBlock label="Token overrides" code={exported} />{/if}
  </section>
  <div class="playground-layout">
    <section class="playground-previews" aria-label="Component previews">
      <Tabs label="Preview sections" bind:value={tab} items={[{ id: 'controls', label: 'Controls' }, { id: 'motion', label: 'Motion' }, { id: 'content', label: 'Content' }]}>
        {#snippet children(selected)}
          {#if selected === 'controls'}
            <div class="stack"><h2>Controls and states</h2><div class="controls"><Button variant="primary">Primary</Button><Button>Secondary</Button><Button variant="ghost">Ghost</Button><Button variant="danger">Destructive</Button><Button disabled>Disabled</Button><Button loading>Loading</Button><Tooltip label="Create a new conversation"><Button aria-label="New conversation"><Icon name="newChat" /></Button></Tooltip></div>
              <div class="controls"><ModePicker {mode} onselect={async value => { mode = value; return true; }} /><Badge>Synchronized</Badge><Badge tone="error">Error</Badge></div>
              <Field label="Name" placeholder="Workspace name" /><Field label="Invalid field" value="Invalid value" error="Choose an existing workspace." />
              <Select label="Select example" bind:value={selection} options={[{ value: 'first', label: 'First option' }, { value: 'second', label: 'Second option' }, { value: 'third', label: 'Third option' }]} />
              <div class="settings-row"><span>Inline setting</span><Select label="Inline select example" variant="inline" bind:value={selection} options={[{ value: 'first', label: 'First option' }, { value: 'second', label: 'Second option' }, { value: 'third', label: 'Third option' }]} /></div>
              <div class="controls"><Choice label="Checkbox" /><Choice label="Disabled choice" disabled /><Choice kind="radio" name="sample" label="First radio" /><Choice kind="radio" name="sample" label="Second radio" /></div>
              <div class="controls"><Popover label="Popover">{#snippet children(close)}<p>Keyboard-accessible contextual content.</p><Button onclick={close}>Done</Button>{/snippet}</Popover>
                <Popover label="Context menu" context>{#snippet children(close)}<button class="ds-menu-item" role="menuitem" tabindex="-1" onclick={close}>Inspect</button><button class="ds-menu-item" role="menuitem" tabindex="-1" onclick={close}>Copy path</button>{/snippet}</Popover>
                <Button onclick={async () => result = await confirmAction('This preview performs no operation.') ? 'Confirmed' : 'Cancelled'}>Open modal</Button></div><p role="status">{result}</p>
            </div>
          {:else if selected === 'motion'}
            <div class="stack"><h2>Interruptible motion</h2><div class="controls"><Choice kind="switch" label="Agent active" bind:checked={active} /><AgentStatus {active} label={active ? 'Working' : 'Complete'} /></div>
              <Select label="Reveal direction" bind:value={direction} options={['down', 'up', 'left', 'right'].map(value => ({ value, label: value }))} />
              <div class="controls"><Button onclick={() => visible = !visible}>Toggle reveal</Button><Button onclick={replay}>Replay motion</Button><Button onclick={() => toast = !toast}>Toggle toast</Button></div>
              {#if visible}<div class="playground-sample" transition:reveal={{ direction: direction as 'down' | 'up' | 'left' | 'right' }}>Directional clipping reveal</div><article class="conversation-message" in:appear>Message entrance. Text updates do not replay this transition.</article>{/if}
              <Disclosure title="Expandable content" bind:open={expanded}><p>Unknown intrinsic height, no max-height approximation.</p><Button onclick={() => extra = !extra}>Change content height</Button><div class="ds-resize" use:resize><div class="ds-resize-content">{#if extra}<p class="playground-sample">Content can change during an animation. Resize retargets from the current visual size and restores its intrinsic size when complete.</p>{/if}</div></div></Disclosure>
              <div class="playground-panel"><ResizablePanel label="preview panel"><p class="playground-sample">Drag the divider or focus it and use the arrow keys. Manual resizing is direct.</p></ResizablePanel><p class="playground-sample">Flexible content</p></div>
              <Button onclick={() => collapsed = !collapsed}>Toggle sidebar</Button>
              <div class="live-shell playground-panel"><Sidebar {collapsed} label="Preview sidebar"><Button class="sidebar-action" aria-label="New conversation"><Icon name="newChat" /><span class="sidebar-label">New conversation</span></Button><nav class="recent-sessions"><p class="secondary">Recent conversations</p></nav></Sidebar><p class="playground-sample">Sidebar content</p></div>
            </div>
          {:else}
            <div class="stack"><h2>Conversation and inspection</h2><div class="home-mark"><Buoy /></div><Notice title="Technical validation complete">Human validation remains a separate action.</Notice>
              <TaskProgress complete={1} total={2} label="Construction" />
              <article class="conversation-message user-message"><strong>You</strong><p>Keep this change understandable.</p></article>
              <Disclosure title="Activity · 1"><Disclosure title="read · src/main.ts · Complete"><CodeBlock label="Result" code={'export const ready = true;'} /></Disclosure></Disclosure>
              <Disclosure title="Objective plan" class="live-objective"><p>A coherent, testable outcome.</p></Disclosure>
              <CodeBlock label="Historical patch" diff code={'@@ -1 +1 @@\n-const ready = false;\n+const ready = true;'} />
              <Composer id="preview-composer" label="Composer" bind:value={draft} onsubmit={() => { draft = ''; toast = true; }} />
            </div>
          {/if}
        {/snippet}
      </Tabs>
    </section>
    <aside class="playground-tokens" aria-label="Token editor"><h2>Tokens</h2><Field label="Filter tokens" bind:value={search} placeholder="reveal, color, radius…" />
      <p class="secondary">CSS values apply immediately. Reset any token or export your overrides.</p>
      {#each names.filter(name => name.includes(search.toLowerCase())) as name}<div class="token-row"><label><span>{name}</span><input aria-label={name} value={changes[name] ?? defaults[name] ?? ''} oninput={event => update(name, event.currentTarget.value)} /></label><Button variant="ghost" aria-label={`Reset ${name}`} onclick={() => reset(name)}>Reset</Button></div>{/each}
    </aside>
  </div>
</main>
<div class="playground-toasts">{#if toast}<Toast message="Preview notification" onclose={() => toast = false} />{/if}</div>
