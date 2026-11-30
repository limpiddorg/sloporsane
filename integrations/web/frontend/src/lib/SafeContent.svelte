<script lang="ts">
  // Only sos_web.content may produce this HTML. Raw fixture/user/tool text is never passed here.
  let { html }: { html: string } = $props();
</script>

<div class="rich-content">{@html html}</div>
