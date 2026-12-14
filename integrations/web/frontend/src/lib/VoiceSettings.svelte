<script lang="ts">
  import { onMount } from 'svelte';
  import type { DaemonConnection, Payload } from './daemon';
  import Button from './Button.svelte';
  import StatusBox from './StatusBox.svelte';

  let { connection }: { connection: DaemonConnection } = $props();
  let catalog = $state<Payload>();
  let error = $state(''), busy = $state(false), deleting = $state('');
  let timer: ReturnType<typeof setTimeout>, closed = false;
  const mib = (bytes: number) => `${Math.ceil(bytes / 1048576)} MiB`;

  async function update(type = 'voice.get', model = '', language = catalog?.info.voice.language) {
    if (busy) return;
    clearTimeout(timer);
    busy = true;
    error = deleting = '';
    try { catalog = await connection.request(type, { model, language }); }
    catch (e) { error = (e as Error).message; }
    finally {
      busy = false;
      if (!closed && catalog?.downloading && !error) timer = setTimeout(() => update(), 600);
    }
  }
  onMount(() => {
    void update();
    return () => { closed = true; clearTimeout(timer); };
  });
</script>

<section class="settings-section" aria-label="Voice">
  <div class="settings-copy">
    <h4>Dictation</h4>
    <p>Press F8 in a draft or click the microphone. Press again to transcribe, or Escape to discard. Up to 60 seconds. Nothing is sent to chat automatically.</p>
  </div>
  {#if error}<StatusBox error title={error} /><Button onclick={() => update()}>Refresh</Button>{/if}
  {#if catalog}
    {@const voice = catalog.info.voice}
    <div class="settings-row">
      <div class="settings-copy"><h4>{voice.name || 'Off'}</h4><p>Applies to all clients of this daemon.</p></div>
      <select aria-label="Dictation language" disabled={busy} value={voice.language} onchange={event => update('voice.select', voice.model, event.currentTarget.value)}>
        <option value="auto">Auto</option><option value="fr">French</option><option value="en">English</option>
        <option value="de">German</option><option value="it">Italian</option><option value="es">Spanish</option><option value="pt">Portuguese</option>
      </select>
      {#if voice.model}<Button disabled={busy} onclick={() => update('voice.select')}>Disable</Button>{/if}
    </div>
    {#if catalog.downloadError}<StatusBox error title={catalog.downloadError} />{/if}
    {#each [false, true] as cloud}
      <div class="settings-copy">
        <h4>{cloud ? 'Cloud API' : 'On daemon'}</h4>
          <p>{cloud ? 'Audio goes to the selected provider using its connected API key. OAuth is not supported.' : 'Models download from Hugging Face to the connected daemon. No audio goes to a cloud provider. On CPU, start with Base and select your language. Turbo can take several minutes.'}</p>
      </div>
      {#each catalog.models.filter((item: Payload) => item.cloud === cloud) as item (item.id)}
        <div class="settings-row">
          <div class="settings-copy"><h4>{item.name}</h4>
            {#if !cloud}<p>{mib(item.bytes)}{item.installed ? ' · Installed' : ''}</p>{/if}
            {#if catalog.downloading === item.id}
              <progress aria-label="Downloading {item.name}" max={item.bytes} value={catalog.received}></progress>
              {Math.floor(catalog.received * 100 / item.bytes)}%
            {/if}
          </div>
          {#if voice.model === item.id}<span>Active</span>
          {:else if catalog.downloading === item.id}<Button disabled={busy} onclick={() => update('voice.cancel', item.id)}>Cancel</Button>
          {:else if !cloud && !item.installed}
            <Button disabled={busy || !!catalog.downloading} onclick={() => update('voice.download', item.id)}>Download</Button>
          {:else if deleting === item.id}
            <Button disabled={busy} onclick={() => update('voice.delete', item.id)}>Confirm delete</Button>
            <Button onclick={() => deleting = ''}>Keep</Button>
          {:else}
            <Button disabled={busy} onclick={() => update('voice.select', item.id)}>Use</Button>
            {#if !cloud}<Button variant="ghost" disabled={busy} onclick={() => deleting = item.id}>Delete</Button>{/if}
          {/if}
        </div>
      {/each}
    {/each}
  {:else if busy}<p role="status">Loading voice settings…</p>{/if}
</section>
<style>
  .settings-row { flex-wrap: wrap; }
  .settings-copy { flex: 1 1 12rem; }
  progress { max-width: 70%; vertical-align: middle; }
</style>
