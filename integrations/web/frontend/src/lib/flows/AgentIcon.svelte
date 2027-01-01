<script module lang="ts">
  import { BookOpen, Bot, Brain, Bug, CodeXml, Compass, Diamond, Files, FileText, FlaskConical, GitBranch, GitMerge,
    GitPullRequest, Layers, Lightbulb, ListChecks, MessageSquare, NotebookPen, PenTool, ScanSearch,
    ScrollText, Search, ShieldCheck, Sparkles, Terminal, UserRound, UserRoundCheck } from '@lucide/svelte';

  const glyphs = {
    bot: Bot, brain: Brain, 'code-xml': CodeXml, 'scan-search': ScanSearch, 'flask-conical': FlaskConical,
    'git-pull-request': GitPullRequest, 'shield-check': ShieldCheck, bug: Bug, 'list-checks': ListChecks,
    'notebook-pen': NotebookPen, 'book-open': BookOpen, lightbulb: Lightbulb, 'git-branch': GitBranch,
    'git-merge': GitMerge, 'message-square': MessageSquare, 'pen-tool': PenTool, files: Files,
    'file-text': FileText, layers: Layers, 'scroll-text': ScrollText, search: Search, terminal: Terminal,
    'user-round': UserRound, 'user-round-check': UserRoundCheck, sparkles: Sparkles,
  };
  export const agentIcons = Object.keys(glyphs);
  export const agentColors = {
    mist: 'var(--color-text-secondary)', cyan: 'var(--color-info)', yellow: 'var(--color-attention)',
    coral: 'var(--color-tool)', algae: 'var(--color-skill)',
  };
</script>

<script lang="ts">
  let { icon, color, size = 'md' }: { icon: string; color: string; size?: 'md' | 'lg' } = $props();
  const Glyph = $derived(icon === 'diamond' ? Diamond : icon === 'compass' ? Compass : Object.hasOwn(glyphs, icon) ? glyphs[icon as keyof typeof glyphs] : Bot);
  const tint = $derived(Object.hasOwn(agentColors, color) ? agentColors[color as keyof typeof agentColors] : agentColors.mist);
</script>

<span class="ds-icon ds-icon-{size}" style:color={tint} aria-hidden="true"><Glyph size="100%" strokeWidth="var(--icon-stroke-width)" /></span>
