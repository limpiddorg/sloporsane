<script lang="ts">
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { imageUrl, type Attachment, type ImageAttachment } from './attachments';
  let { attachment, onclose, onAnnotate }: {
    attachment: Attachment; onclose: () => void; onAnnotate?: (image: ImageAttachment) => void;
  } = $props();
</script>
<FeatureDialog title="Attachment details" {onclose}>
  <p>{attachment.name} · {attachment.size.toLocaleString()} bytes</p>
  {#if attachment.kind === 'text'}<pre>{attachment.text}</pre>
  {:else}<img src={imageUrl(attachment)} alt={attachment.name} style="max-width:100%;max-height:60vh" />{/if}
  {#snippet actions()}
    {#if attachment.kind === 'image' && onAnnotate}
      {@const image = attachment}
      <Button onclick={() => onAnnotate?.(image)}><Icon name="pencil" size="sm" />{image.annotation ? 'Edit annotation' : 'Annotate'}</Button>
    {/if}
  {/snippet}
</FeatureDialog>
