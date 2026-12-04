<script lang="ts">
  import type { Snippet } from 'svelte';
  let { id, title, heading = 'normal', scrollable = false, children }: {
    id: string;
    title: string;
    heading?: 'normal' | 'sessions';
    scrollable?: boolean;
    children: Snippet;
  } = $props();
</script>

<section class="pane" aria-labelledby="{id}-heading">
  <header class:sessions-heading={heading === 'sessions'}><h2 id="{id}-heading">{title}</h2></header>
  <!-- svelte-ignore a11y_no_noninteractive_tabindex (Named scroll regions need native keyboard access, not an application role.) -->
  <div class="pane-body" class:scrollable tabindex={scrollable ? 0 : undefined}
    role={scrollable ? 'region' : undefined} aria-label={scrollable ? `${title} content` : undefined}>
    {@render children()}
  </div>
</section>
