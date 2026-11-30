<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './Button.svelte';
  import { attachmentHint, type LocalFiles } from './local-files.svelte';
  import { preserveComposerFocus } from './focus';
  let { files, draftKey, draftLabel, connected, title, note }: {
    files: LocalFiles; draftKey: string | null; draftLabel: string; connected: boolean;
    title: string; note: (text: string) => void;
  } = $props();
  let picker: HTMLInputElement;
  let pickerDraft: string | null;
  let dragging = $state(false);
  let notifications = $state(false);
  let supported = $state(false);
  let asking = $state(false);
  const notificationSupported = () => 'Notification' in window && isSecureContext;

  function add(incoming: File[]) {
    if (!connected || !draftKey) { note('Open an editable Discussion draft before attaching files.'); return; }
    note(files.add(draftKey, incoming));
  }
  function dragover(event: DragEvent) {
    if (!event.dataTransfer?.types.includes('Files')) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = connected && draftKey ? 'copy' : 'none';
    dragging = true;
  }
  function drop(event: DragEvent) {
    if (!event.dataTransfer?.types.includes('Files')) return;
    event.preventDefault();
    dragging = false;
    if ([...event.dataTransfer.items].some(item => item.webkitGetAsEntry?.()?.isDirectory)) {
      note('Drop files, not folders.'); return;
    }
    add([...event.dataTransfer.files]);
  }
  async function enableNotifications() {
    supported = notificationSupported();
    if (!supported) { note('Notifications are unavailable in this browser.'); return; }
    if (notifications) { notifications = false; return; }
    asking = true;
    try {
      const permission = Notification.permission === 'default' ? await Notification.requestPermission() : Notification.permission;
      notifications = permission === 'granted';
      note(notifications ? 'Test notifications enabled. No automatic task notifications are sent.' : 'Notifications are blocked. You can change this in browser site settings.');
    } catch { note('Notifications are unavailable in this browser.'); }
    finally { asking = false; }
  }
  function testNotification() {
    if (!connected || !notifications || !notificationSupported() || Notification.permission !== 'granted') return;
    try {
      const notification = new Notification('SOS preview · test', {
        body: `${title}: this is a test, not a task result.`, tag: 'sos-preview-test',
      });
      notification.onclick = () => { window.focus(); notification.close(); };
      note('Test notification sent. The preview does not run background tasks.');
    } catch { note('This browser could not display the notification.'); }
  }
  onMount(() => { supported = notificationSupported(); });
</script>

<svelte:document ondragover={dragover} ondrop={drop} ondragleave={event => { if (!event.relatedTarget) dragging = false; }} />
<section id="browser-tools" class:dragging aria-label="Local browser features">
  <div class="browser-controls">
    <span id="draft-label" class="secondary">{draftLabel}</span>
    <input bind:this={picker} id="file-picker" type="file" multiple hidden onchange={() => {
      if (draftKey && draftKey === pickerDraft) add([...(picker.files ?? [])]);
      else note('The selected draft changed. Please choose the files again.');
      picker.value = '';
    }} />
    <Button id="attach-files" disabled={!connected || !draftKey} onpointerdown={preserveComposerFocus}
      onclick={() => { pickerDraft = draftKey; picker.click(); }}>Attach files</Button>
    <Button id="notifications" disabled={!supported || asking} onclick={enableNotifications}>
      {!supported ? 'Notifications unavailable' : notifications ? 'Notifications: on' : 'Enable notifications'}
    </Button>
    <Button id="test-notification" disabled={!connected || !notifications || !supported} onclick={testNotification}>Test notification</Button>
  </div>
  {#if draftKey && files.drafts[draftKey]?.length}
    <div id="attachments" aria-label="Local attachments">
      {#each files.drafts[draftKey] as item (item.id)}
        <div class="attachment">
          {#if item.url}<img src={item.url} alt={item.file.name} onerror={event => (event.currentTarget as HTMLImageElement).hidden = true} />{/if}
          <span>{item.file.name} ({Math.ceil(item.file.size / 1024)} KiB)</span>
          <Button aria-label={`Remove ${item.file.name}`} onpointerdown={preserveComposerFocus}
            onclick={() => { if (draftKey) files.remove(draftKey, item); note(attachmentHint); }}>Remove</Button>
        </div>
      {/each}
    </div>
  {/if}
  <p class="secondary attachment-hint">{attachmentHint}</p>
</section>
