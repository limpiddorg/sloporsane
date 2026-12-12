<script lang="ts">
  import { ArrowUp, Check, ChevronDown, ChevronRight, Copy, GitBranch, History, Link2, Maximize2, Minimize2, Menu, Plus, Redo2, Settings, Square, SquarePen, Undo2, X } from '@lucide/svelte';
  const icons = { arrowUp: ArrowUp, check: Check, chevronDown: ChevronDown, chevronRight: ChevronRight, copy: Copy,
    link: Link2, menu: Menu, plus: Plus, settings: Settings, stop: Square, newChat: SquarePen, close: X, resume: History, undo: Undo2, redo: Redo2, branch: GitBranch, expand: Maximize2, restore: Minimize2 };
  let { name, size = 'md' }: { name: keyof typeof icons; size?: 'xs' | 'sm' | 'md' | 'lg' | 'xl' } = $props();
  let Glyph = $derived(icons[name]);
</script>
<span class="ds-icon ds-icon-{size}" aria-hidden="true"><Glyph size="100%" strokeWidth="var(--icon-stroke-width)" /></span>
