<script lang="ts">
  import { ArrowUp, Brain, Check, ChevronDown, ChevronLeft, ChevronRight, Copy, Download, Ellipsis, File, Folder, GitBranch, History, Link2, Lock, Maximize2, Minimize2, Menu, MessageCircleDashed, Pencil, Pin, Plus, Redo2, RefreshCw, Settings, Square, SquareCheck, SquarePen, Tag, Terminal, Trash2, Undo2, X } from '@lucide/svelte';
  import { ArrowRight, BookOpen, ChevronFirst, ChevronLast, Clock, Compass, Flag, GitFork, GripVertical, Inbox, MessageSquareText, NotebookText, Waves } from '@lucide/svelte';
  const icons = { temporaryChat: MessageCircleDashed, refresh: RefreshCw, arrowUp: ArrowUp, check: Check, chevronDown: ChevronDown, chevronLeft: ChevronLeft, chevronRight: ChevronRight, copy: Copy, download: Download, pencil: Pencil, tag: Tag, select: SquareCheck, trash: Trash2,
    chevronFirst: ChevronFirst, chevronLast: ChevronLast,
    arrowRight: ArrowRight, book: BookOpen, clock: Clock, compass: Compass, grip: GripVertical, inbox: Inbox, parallel: GitFork, workflow: Waves,
    review: MessageSquareText, plan: NotebookText, flag: Flag,
    lock: Lock, file: File, brain: Brain, folder: Folder, terminal: Terminal, link: Link2, menu: Menu, more: Ellipsis, pin: Pin, plus: Plus, settings: Settings, stop: Square, newChat: SquarePen, close: X, resume: History, undo: Undo2, redo: Redo2, branch: GitBranch, expand: Maximize2, restore: Minimize2 };
  let { name, size = 'md' }: { name: keyof typeof icons; size?: 'xs' | 'sm' | 'md' | 'lg' | 'xl' } = $props();
  let Glyph = $derived(icons[name]);
</script>
<span class="ds-icon ds-icon-{size}" class:tag-icon={name === 'tag'} aria-hidden="true"><Glyph size="100%" strokeWidth="var(--icon-stroke-width)" /></span>
