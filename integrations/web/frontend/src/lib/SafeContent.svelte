<script lang="ts">
  import { mount, unmount, type Snippet } from 'svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  // Only renderer output is allowed here. Never mount raw file or message HTML.
  let { html, posters, backdrop }: { html: string; posters?: (root: HTMLElement) => () => void; backdrop?: Snippet } = $props();
  let content: HTMLElement;
  $effect(() => {
    if (html.includes('class="conversation-video"')) return posters?.(content);
  });
  $effect(() => {
    if (!html.includes('class="md-code"')) return;
    const blocks: ReturnType<typeof mount>[] = [];
    const visible = new IntersectionObserver(entries => {
      for (const { target, isIntersecting } of entries) {
        if (!isIntersecting || !content.contains(target)) continue;
        visible.unobserve(target);
        const source = target.querySelector('pre > code');
        if (!source) continue;
        const language = source.className.match(/^language-([\w+-]+)/)?.[1] ?? '';
        const code = source.textContent?.replace(/\n$/, '') ?? '';
        target.replaceChildren();
        blocks.push(mount(CodeBlock, { target, props: { code, label: language || 'Code', path: language } }));
      }
    });
    content.querySelectorAll('.md-code').forEach(node => visible.observe(node));
    return () => { visible.disconnect(); blocks.forEach(block => void unmount(block)); };
  });
</script>

<div class="rich-content" bind:this={content}>{@html html}{@render backdrop?.()}</div>
