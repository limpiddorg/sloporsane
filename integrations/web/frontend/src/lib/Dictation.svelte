<script lang="ts">
  import { onMount } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, voice, target, onsettings, onerror, oninsert }: {
    connection: DaemonConnection; voice: Payload; target: string; onsettings: () => void;
    onerror: (message: string) => void; oninsert: (text: string, literal: boolean) => void;
  } = $props();
  let phase = $state<'idle' | 'opening' | 'recording' | 'transcribing'>('idle');
  let elapsed = $state(0), level = $state(0);
  let destination = $state('');
  let sequence = 0, recorder: MediaRecorder | undefined, context: AudioContext | undefined;
  let meter: ReturnType<typeof setInterval>, deadline: ReturnType<typeof setTimeout>;
  let button: HTMLButtonElement;
  let label = $derived(phase === 'opening' || phase === 'transcribing' ? 'Cancel dictation' :
    phase === 'recording' ? 'Stop and transcribe' : voice.model ? 'Start dictation' : 'Set up dictation');

  function release() {
    clearInterval(meter); clearTimeout(deadline);
    if (recorder?.state === 'recording') recorder.stop();
    recorder?.stream.getTracks().forEach(track => track.stop());
    recorder = undefined;
    void context?.close(); context = undefined;
  }
  function cancel() {
    sequence++;
    if (phase === 'transcribing') void connection.request('voice.abort').catch(() => {});
    phase = 'idle'; release();
  }
  function fail(id: number, error: unknown) {
    if (sequence !== id) return;
    sequence++;
    phase = 'idle'; release(); onerror((error as Error).message || 'Microphone unavailable.');
  }
  async function transcribe(id: number, model: string, audio: Blob, field: HTMLTextAreaElement, original: string) {
    if (id !== sequence) return;
    if (phase !== 'transcribing') { fail(id, new Error('Recording interrupted.')); return; }
    release();
    function checkDraft() {
      if (!field.isConnected || field.disabled || field.value !== original) throw new Error('The draft changed. Dictation discarded.');
    }
    try {
      // Let the browser decode its own recording format and resample before upload.
      const samples = (await new OfflineAudioContext(1, 1, 16000).decodeAudioData(await audio.arrayBuffer())).getChannelData(0);
      if (id !== sequence) return;
      checkDraft();
      const pcm = new DataView(new ArrayBuffer(Math.min(960000, samples.length) * 2));
      for (let i = 0; i < pcm.byteLength / 2; i++) pcm.setInt16(i * 2, Math.max(-32768, Math.min(32767, samples[i] * 32768)), true);
      const bytes = new Uint8Array(pcm.buffer);
      let binary = '';
      for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
      const result = await connection.request('voice.transcribe', { model, pcm: btoa(binary) });
      if (id !== sequence) return;
      checkDraft();
      phase = 'idle';
      if (!result.text) return;
      const before = field.value.slice(0, field.selectionEnd), after = field.value.slice(field.selectionEnd);
      const insert = (/\S$/.test(before) ? ' ' : '') + result.text + (/^\S/.test(after) ? ' ' : '');
      field.setRangeText(insert, field.selectionEnd, field.selectionEnd, 'end');
      oninsert(field.value, !before.trim() && insert.trimStart().startsWith('/'));
      if (!document.querySelector('dialog[open]')) field.focus();
    } catch (error) { fail(id, error); }
  }
  async function toggle() {
    if (phase === 'recording') { phase = 'transcribing'; recorder?.stop(); return; }
    if (phase !== 'idle') { cancel(); return; }
    const model = voice.model;
    if (!model) { onsettings(); return; }
    if (!navigator.mediaDevices?.getUserMedia || !window.MediaRecorder) { onerror('Microphone capture requires HTTPS or a local browser.'); return; }
    const field = document.getElementById(target);
    if (!(field instanceof HTMLTextAreaElement) || field.disabled) return;
    const original = field.value;
    destination = voice.cloud ? `Cloud · ${voice.name}` : 'On daemon';
    const id = ++sequence;
    phase = 'opening';
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1 } });
      if (sequence !== id) { stream.getTracks().forEach(track => track.stop()); return; }
      try { recorder = new MediaRecorder(stream); }
      catch (error) { stream.getTracks().forEach(track => track.stop()); throw error; }
      const chunks: Blob[] = [];
      recorder.ondataavailable = event => chunks.push(event.data);
      recorder.onstop = () => void transcribe(id, model, new Blob(chunks), field, original);
      recorder.onerror = () => fail(id, new Error('Recording failed. Check microphone permissions.'));
      context = new AudioContext();
      const analyser = context.createAnalyser();
      context.createMediaStreamSource(stream).connect(analyser);
      const data = new Float32Array(analyser.fftSize);
      elapsed = level = 0;
      recorder.start(); phase = 'recording';
      const start = performance.now();
      meter = setInterval(() => {
        elapsed = Math.floor((performance.now() - start) / 1000);
        analyser.getFloatTimeDomainData(data);
        level = Math.min(1, Math.max(...data) * 3);
      }, 100);
      deadline = setTimeout(() => { if (phase === 'recording') void toggle(); }, 60000);
    } catch { fail(id, new Error('Could not open the microphone. Check the audio device and browser permissions.')); }
  }
  onMount(() => {
    function key(event: KeyboardEvent) {
      if (event.isComposing || event.altKey || event.ctrlKey || event.metaKey || document.querySelector('dialog[open]')) return;
      if (event.key === 'Escape' && phase !== 'idle') { event.preventDefault(); event.stopPropagation(); cancel(); }
      if (event.key === 'F8' && (phase !== 'idle' || event.target === button || (event.target as HTMLElement)?.id === target)) {
        event.preventDefault(); event.stopPropagation(); if (!event.repeat) void toggle();
      }
    }
    function hidden() { if (document.hidden && (phase === 'opening' || phase === 'recording')) cancel(); }
    document.addEventListener('visibilitychange', hidden);
    window.addEventListener('keydown', key, true);
    window.addEventListener('pagehide', cancel);
    return () => {
      document.removeEventListener('visibilitychange', hidden);
      window.removeEventListener('keydown', key, true); window.removeEventListener('pagehide', cancel); cancel();
    };
  });
</script>

<button class="icon-control" class:active={phase !== 'idle'} type="button" bind:this={button} aria-label={label}
  title="{label} (F8) · {voice.name || 'Voice settings'}" onclick={toggle}>
  <Icon name={phase === 'recording' ? 'stop' : phase === 'idle' ? 'mic' : 'close'} />
</button>
{#if phase !== 'idle'}
  <span class="dictation-status" role="status">{#if phase === 'recording'}{destination} · {elapsed}s / 60s <meter min="0" max="1" value={level} aria-label="Microphone level"></meter>
    {:else}{phase === 'opening' ? 'Opening…' : 'Transcribing…'}{/if}</span>
{/if}
<style>
  .active { color: var(--color-slop); }
  span { font-size: var(--text-description); font-variant-numeric: tabular-nums; }
  meter { width: 2rem; }
</style>
