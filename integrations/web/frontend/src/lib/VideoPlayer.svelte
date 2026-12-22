<script lang="ts">
  import type { WorkspaceVideo } from './workspaceVideo';

  let { stream, name, playOnOpen }: { stream: WorkspaceVideo; name: string; playOnOpen: boolean } = $props();
  let player: HTMLVideoElement;
  let speed = $state(1), ready = $state(false), error = $state('');
  const unsupported = 'Cannot play this video. The file may be damaged or its codec unsupported. Try Download.';

  $effect(() => {
    const controller = new AbortController();
    const play = playOnOpen;
    void stream.attach(player, controller.signal).then(() => {
      if (controller.signal.aborted) return;
      player.focus({ preventScroll: true });
      // A click on Play is explicit. Moving through the gallery only prepares controls.
      if (play) void player.play().catch(() => { /* Some browsers require a second tap on the native controls. */ });
    }).catch(() => {
      if (!controller.signal.aborted) error = 'Video streaming unavailable in this browser. Try Download.';
    });
    return () => controller.abort();
  });
</script>

<!-- svelte-ignore a11y_media_has_caption (Local files may contain their own tracks.) -->
<video bind:this={player} aria-label={name} controls playsinline preload="metadata" controlslist="nodownload noremoteplayback"
  onloadeddata={() => { if (player.videoWidth) ready = true; else { player.pause(); error = unsupported; } }}
  onratechange={() => speed = player.playbackRate}
  onerror={() => error = player.error?.code === MediaError.MEDIA_ERR_NETWORK ? 'Video transfer interrupted. Reopen the file to retry.' : unsupported}>
</video>
{#if error}
  <p role="alert">{error}</p>
{:else}
  <div class="controls">
    <button class="control ghost" type="button" disabled={!ready} aria-label="Forward 10 seconds"
      onclick={() => player.currentTime = Math.min(player.duration, player.currentTime + 10)}>+10 s</button>
    <select class="control" aria-label="Playback speed" value={speed} onchange={event => player.playbackRate = Number(event.currentTarget.value)}>
      {#each [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2] as rate}<option value={rate}>{rate}×</option>{/each}
    </select>
  </div>
{/if}

<style>
  video { flex: 1; width: 100%; min-height: 0; object-fit: contain; background: black; }
  .controls { display: flex; justify-content: center; gap: var(--space-3); padding-top: var(--space-3); }
  select { color: inherit; background: var(--color-inspection); }
  p { color: var(--color-error); text-align: center; }
</style>
