<script lang="ts">
  type Mode = 'sane' | 'slop';
  let { mode, disabled = false, selecting = false, onselect }: {
    mode: Mode; disabled?: boolean; selecting?: boolean; onselect: (mode: Mode) => Promise<boolean>;
  } = $props();
</script>

<button type="button" class="mode-pill mode-toggle {mode}" role="switch"
  aria-label="Slop mode" aria-checked={mode === 'slop'} aria-busy={selecting || undefined}
  title={`Switch to ${mode === 'sane' ? 'Slop' : 'Sane'}`} {disabled}
  onclick={() => { if (!selecting) void onselect(mode === 'sane' ? 'slop' : 'sane'); }}>
  {mode === 'sane' ? 'Sane' : 'Slop'}
</button>
