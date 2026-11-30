<script lang="ts">
  let { title, mode, status, selected = false, disabled = false, onclick }: {
    title: string;
    mode: 'sane' | 'slop';
    status: 'Idle' | 'Running' | 'Needs attention';
    selected?: boolean;
    disabled?: boolean;
    onclick?: () => void;
  } = $props();
</script>

<button type="button" class="session-row" class:selected {disabled} {onclick}
  aria-current={selected ? 'true' : undefined} {title}>
  <span class="session-title"><span aria-hidden="true">{selected ? '▸' : '·'}</span> {title}</span>
  <span class="session-meta">
    <span class="mode-label {mode}">{mode === 'sane' ? 'Sane' : 'Slop'}</span>
    <span class:status-info={status === 'Running'} class:status-attention={status === 'Needs attention'}>{status}</span>
  </span>
</button>
