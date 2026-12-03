<script lang="ts">
  import { onMount } from 'svelte';
  import ScreenScene from './ScreenScene.svelte';
  import Button from '../lib/Button.svelte';
  import Select from '../lib/ui/Select.svelte';
  import CodeBlock from '../lib/ui/CodeBlock.svelte';
  import { screens } from './screens';
  import './screens.css';

  const requested = new URLSearchParams(location.search).get('screen');
  let selected = $state(screens.some(screen => screen.id === requested) ? requested! : 'overview');
  let generation = $state(0), tuning = $state(false), exported = $state(false);
  let overrides = $state<Record<string, string>>({}), defaults = $state<Record<string, string>>({});
  const tokens = ['--color-background', '--color-surface', '--color-control', '--color-info', '--color-attention',
    '--color-tool', '--color-success', '--radius-sm', '--activity-row-height', '--panel-padding', '--workspace-waves-inset', '--workspace-waves-opacity',
    '--color-button', '--conversation-turn-gap', '--prose-block-gap', '--prose-section-gap', '--text-prose-section', '--text-prose-label',
    '--implement-glow-color', '--implement-glow-width', '--implement-glow-opacity', '--implement-glow-fade', '--implement-glow-blur',
    '--implement-glow-duration', '--implement-glow-enabled'];
  onMount(() => {
    const style = getComputedStyle(document.documentElement);
    defaults = Object.fromEntries(tokens.map(name => [name, style.getPropertyValue(name).trim()]));
    return reset;
  });
  function select(id: string) { selected = id; history.replaceState(null, '', `?screen=${encodeURIComponent(id)}`); }
  function update(name: string, value: string) {
    overrides = { ...overrides, [name]: value }; document.documentElement.style.setProperty(name, value);
  }
  function reset() { for (const token of tokens) document.documentElement.style.removeProperty(token); overrides = {}; }
</script>

<div class="screen-gallery">
  <header class="screen-toolbar">
    <div><h1>Screen gallery</h1><p>Synthetic snapshots · no daemon connection · never enter real credentials</p></div>
    <Select label="Screen" value={selected} options={screens.map(screen => ({ value: screen.id, label: screen.title }))} onchange={select} />
    <Button variant="ghost" onclick={() => generation++}>Reset screen</Button>
    <Button variant="ghost" aria-expanded={tuning} onclick={() => tuning = !tuning}>Tweak design</Button>
    <a href="/__design">Components &amp; motion</a>
  </header>
  {#if tuning}
    <section class="screen-tokens" aria-label="Screen tokens">
      <p class="secondary">Page-local overrides. Export CSS to keep your choices; resizing the browser previews responsive layouts.</p>
      <div class="screen-token-grid">{#each tokens as name}<label>{name}<input aria-label={name} value={overrides[name] ?? defaults[name] ?? ''} oninput={event => update(name, event.currentTarget.value)} /></label>{/each}</div>
      <div class="controls"><Button variant="ghost" onclick={reset}>Reset tokens</Button><Button variant="ghost" onclick={() => exported = !exported}>Export CSS</Button></div>
      {#if exported}<CodeBlock label="Screen token overrides" code={`:root {\n${Object.entries(overrides).map(([name, value]) => `  ${name}: ${value};`).join('\n')}\n}`} />{/if}
    </section>
  {/if}
  <section class="screen-stage" aria-label="Screen preview">
    {#key `${selected}/${generation}`}<ScreenScene id={selected} />{/key}
  </section>
</div>
