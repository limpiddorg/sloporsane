<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';
  import type { DaemonConnection } from './daemon';

  let { connection, sessionId, connected, allowInput, onclose }: {
    connection: DaemonConnection; sessionId: string; connected: boolean; allowInput: boolean; onclose: () => void;
  } = $props();
  const labels = { agent: 'Agent in control', mine: 'You control the desktop', other: 'Another viewer is in control', paused: 'Agent paused' };
  type Point = { x: number; y: number };
  type Frame = { control: keyof typeof labels; width: number; height: number; data: string; click?: Point; recording: boolean };
  type Input = { tool: 'click' | 'move' | 'drag' | 'scroll' | 'type' | 'key'; arguments: Record<string, string | number> };
  let dialog: HTMLDialogElement;
  let frame = $state.raw<Frame>();
  let pending = $state(false), error = $state('');
  let inputMode = $state('type'), text = $state('');
  const tooLong = $derived(inputMode === 'type' && new TextEncoder().encode(text).length > 65536);
  let start: (Point & { pointer: number; button: number }) | undefined;
  let timer: ReturnType<typeof setTimeout>;
  let generation = 0;
  const mine = $derived(frame?.control === 'mine');
  const interactive = $derived(mine && allowInput && connected && !pending);

  function stop(message = '') {
    ++generation;
    clearTimeout(timer);
    pending = false; frame = undefined; start = undefined; text = ''; error = message;
  }
  async function update(action: 'frame' | 'take' | 'release' | 'input', input?: Input) {
    if (!connected || pending || connection.state.session?.id !== sessionId || (input && !interactive)) return;
    // A user action supersedes a pending poll. Only reads are scheduled, never actions.
    const request = ++generation;
    clearTimeout(timer);
    error = ''; pending = action !== 'frame';
    try {
      const reply = await connection.request('desktop.view', { sessionId, action, ...input });
      if (request !== generation || !connected || connection.state.session?.id !== sessionId) return;
      if (reply.type !== 'desktop.view' || (reply.sessionId !== undefined && reply.sessionId !== sessionId)) throw new Error();
      if (reply.active === false) { stop('No active desktop in this conversation.'); return; }
      if (reply.active !== true || !Object.hasOwn(labels, reply.control) || !Number.isSafeInteger(reply.width) || reply.width < 1 ||
          !Number.isSafeInteger(reply.height) || reply.height < 1 || !reply.data || typeof reply.data !== 'string') throw new Error();
      if (reply.control !== 'mine') { start = undefined; text = ''; }
      frame = reply as Frame;
      pending = false;
      timer = setTimeout(() => void update('frame'), 500);
    } catch {
      if (request === generation) stop(action === 'frame' ? 'Desktop unavailable.' : 'Action not confirmed. Check the desktop before trying again.');
    }
  }
  onMount(() => dialog.showModal());
  $effect(() => {
    if (connected) untrack(() => void update('frame'));
    return () => stop();
  });

  function point(event: MouseEvent) {
    const bounds = (event.currentTarget as HTMLElement).getBoundingClientRect();
    const pixel = (offset: number, size: number, pixels: number) => Math.min(pixels - 1, Math.max(0, Math.floor(offset * pixels / size)));
    return { x: pixel(event.clientX - bounds.left, bounds.width, frame!.width), y: pixel(event.clientY - bounds.top, bounds.height, frame!.height) };
  }
  function down(event: PointerEvent) {
    if (!interactive || !event.isPrimary || event.button > 2) return;
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
    start = { ...point(event), pointer: event.pointerId, button: event.button + 1 };
  }
  function up(event: PointerEvent) {
    if (!interactive || !start || start.pointer !== event.pointerId) return;
    const { x, y, button } = start;
    start = undefined;
    const end = point(event);
    if (button === 1 && Math.hypot(end.x - x, end.y - y) > 3)
      void update('input', { tool: 'drag', arguments: { x, y, toX: end.x, toY: end.y } });
    else if (event.shiftKey) void update('input', { tool: 'move', arguments: end });
    else void update('input', { tool: 'click', arguments: { ...end, button, count: event.altKey ? 2 : 1 } });
  }
  function wheel(event: WheelEvent) {
    if (!mine || !allowInput || !event.deltaY || event.ctrlKey) return;
    event.preventDefault();
    if (!interactive || start) return;
    const steps = Math.sign(event.deltaY) * Math.min(20, Math.ceil(Math.abs(event.deltaY) / (event.deltaMode ? 1 : 100)));
    void update('input', { tool: 'scroll', arguments: { ...point(event), steps } });
  }
  function send(event: SubmitEvent) {
    event.preventDefault();
    if (!text || tooLong || !interactive) return;
    void update('input', inputMode === 'key' ? { tool: 'key', arguments: { chord: text } } : { tool: 'type', arguments: { text } });
    text = '';
  }
</script>

<dialog use:modal bind:this={dialog} class="ds-modal" aria-label="Live desktop" oncancel={event => { event.preventDefault(); onclose(); }}>
  <header>
    <h2 class="type-subsection">Live desktop</h2>
    {#if frame}
      {#if frame.recording}<strong class="recording">Recording</strong>{/if}
      <span class="secondary" role="status">{labels[frame.control]}</span>
      {#if mine}<Button disabled={pending} onclick={() => update('release')}>Return control</Button>
      {:else if frame.control !== 'other'}<Button disabled={pending} onclick={() => update('take')}>{allowInput ? 'Pause and take control' : 'Pause desktop'}</Button>{/if}
    {/if}
    <button class="icon-control" type="button" aria-label="Close desktop viewer" title="Close (Esc)" onclick={onclose}><Icon name="close" /></button>
  </header>
  {#if !connected}<p role="status">Disconnected. Waiting for the conversation to reconnect. Inputs are not replayed.</p>
  {:else if error}<p role="alert">{error} <Button onclick={() => update('frame')}>Retry</Button></p>
  {:else if !frame}<p role="status">Loading desktop…</p>
  {:else}
    <div class="display" class:mine={mine && allowInput}>
      <img src={`data:image/png;base64,${frame.data}`} alt="Live desktop" draggable="false"
        onpointerdown={down} onpointerup={up} onlostpointercapture={() => start = undefined} onwheel={wheel}
        oncontextmenu={event => { if (mine) event.preventDefault(); }} onerror={() => stop('Unable to display this frame.')} />
      {#if frame.click}<span class="click" aria-hidden="true" style:left={`${100 * frame.click.x / frame.width}%`} style:top={`${100 * frame.click.y / frame.height}%`}></span>{/if}
    </div>
    {#if mine && allowInput}
      <form onsubmit={send} autocomplete="off">
        <select aria-label="Desktop input" bind:value={inputMode} onchange={() => text = ''}>
          <option value="type">Type text</option><option value="key">Press key</option>
        </select>
        {#if inputMode === 'key'}
          <input bind:value={text} aria-label="Key or chord" autocomplete="off" spellcheck="false"
            placeholder="Return, Ctrl+l, Shift+Tab" pattern="[ -~]+" maxlength="64" />
        {:else}
          <textarea rows="2" bind:value={text} aria-label="Desktop text" autocomplete="off" spellcheck="false"
            aria-invalid={tooLong} placeholder="UTF-8 text · Never enter secrets"></textarea>
        {/if}
        <Button type="submit" disabled={!interactive || !text || tooLong}>Send input</Button>
      </form>
      {#if tooLong}<p role="alert">Desktop text exceeds 65,536 UTF-8 bytes.</p>{/if}
      {#if inputMode === 'type' && text.includes('\n')}<p class="type-metadata">Pasting multiple lines into a terminal may run commands.</p>{/if}
      <p class="secondary type-metadata">Click, drag or scroll. Shift-click to move, Alt-click to double-click.</p>
    {/if}
    {#if mine}<p class="secondary type-metadata">Closing this viewer leaves the agent paused. Return control to resume.</p>{/if}
    {#if !allowInput}<p class="secondary type-metadata">Desktop input requires Slop mode.</p>{/if}
    <p class="type-metadata">Never enter secrets. The agent can see this desktop.</p>
  {/if}
</dialog>

<style>
  dialog { width: min(80rem, calc(100vw - 2rem)); overflow: auto; }
  header, form { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
  header button { margin-left: auto; }
  input, textarea { flex: 1 1 12rem; min-width: 0; }
  .recording { color: var(--color-slop); font-size: var(--text-control); }
  .display { width: fit-content; max-width: 100%; margin-inline: auto; position: relative; }
  img { display: block; max-width: 100%; max-height: 64dvh; user-select: none; }
  .mine img { touch-action: none; cursor: crosshair; }
  .click { position: absolute; transform: translate(-50%, -50%); pointer-events: none; width: 1.5rem; height: 1.5rem; border-radius: 50%; border: 3px solid var(--color-slop); box-shadow: 0 0 0 1px white; }
</style>
