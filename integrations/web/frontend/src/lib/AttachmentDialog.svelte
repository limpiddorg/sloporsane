<script lang="ts">
  import FeatureDialog from './FeatureDialog.svelte';
  import type { Attachment } from './attachments';
  let { attachment, onclose }: { attachment: Attachment; onclose: () => void } = $props();
</script>
<FeatureDialog title="Attachment details" {onclose}>
  <p>{attachment.name} · {attachment.size.toLocaleString()} bytes</p>
  {#if attachment.kind === 'text'}<pre>{attachment.text}</pre>
  {:else}<img src={`data:${attachment.mime};base64,${attachment.data}`} alt={attachment.name} style="max-width:100%;max-height:60vh" />{/if}
</FeatureDialog>
