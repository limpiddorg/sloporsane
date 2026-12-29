<script lang="ts">
  let { status }: { status: string } = $props();
</script>
<p class="wait-status" role="status"><span class="wait-label">{status.replace(/[.\u2026]+$/, '')}</span><span class="wait-dots" aria-hidden="true"><span>.</span><span>.</span><span>.</span></span></p>
<style>
  /* Match the Activity title, including the chevron's negative leading margin. */
  .wait-status { color: white; overflow-wrap: anywhere; margin-inline-start: calc(var(--activity-indent, 0px) + var(--icon-sm) * 2 / 3 + var(--icon-label-gap)); }
  .wait-dots { display: inline-block; width: 1.5em; }
  @media (prefers-reduced-motion: no-preference) {
    .wait-label { background: linear-gradient(100deg, #aab4bf 25%, white 45%, white 55%, #aab4bf 75%); background-size: 300% 100%; background-clip: text; -webkit-text-fill-color: transparent; animation: shimmer 3s linear infinite; }
    .wait-dots span { animation: dots 1.5s steps(1) infinite; }
    .wait-dots span:nth-child(2) { animation-delay: .5s; }
    .wait-dots span:nth-child(3) { animation-delay: 1s; }
  }
  @keyframes shimmer { from { background-position: 100% 0; } to { background-position: -50% 0; } }
  @keyframes dots { 0%, 66% { opacity: 1; } 67%, 100% { opacity: 0; } }
</style>
