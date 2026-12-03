<script lang="ts">
  import { ArrowUp, Check, ChevronDown, ChevronRight, Copy, Menu, Plus, Settings, Square, SquarePen, X } from '@lucide/svelte';
  const icons = { arrowUp: ArrowUp, check: Check, chevronDown: ChevronDown, chevronRight: ChevronRight, copy: Copy,
    menu: Menu, plus: Plus, settings: Settings, stop: Square, newChat: SquarePen, close: X };
  let { name, size = 'md' }: { name: keyof typeof icons; size?: 'xs' | 'sm' | 'md' | 'lg' | 'xl' } = $props();
  let Glyph = $derived(icons[name]);
</script>
<span class="ds-icon ds-icon-{size}" aria-hidden="true"><Glyph size="100%" strokeWidth="var(--icon-stroke-width)" /></span>
