<script lang="ts">
  import { loop, appear } from './motion';
  let { label, active = false }: { label: string; active?: boolean } = $props();
</script>
<span class="ds-agent" role="status" aria-live="polite" data-active={active}>
  {#key active}<span class="ds-agent-dot" aria-hidden="true" use:loop={{ kind: 'dot', active }} in:appear={{ kind: 'status' }}></span>{/key}
  <span class="ds-agent-label">{label}{#if active}<span class="ds-agent-sweep" aria-hidden="true" use:loop={{ kind: 'sweep', active }}>{label}</span>{/if}</span>
</span>
