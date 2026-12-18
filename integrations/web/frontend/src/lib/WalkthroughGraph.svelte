<script lang="ts">
  import { short, type Commit, type Graph } from './walkthrough';

  let { graph, branch, start, end, prior, local, disabled, pick, browse }: {
    graph: Graph; branch: string; start: string; end: string; prior?: string; local: boolean; disabled: boolean;
    pick: (commit: Commit) => void; browse: () => void;
  } = $props();
  const points = $derived(graph.points);
  const fork = $derived(!!graph.target);
  const first = $derived(points.findIndex(p => p.hash === start));
  const last = $derived(points.findIndex(p => p.hash === end));
  const saved = $derived(points.findIndex(p => p.hash === prior));
  const bottom = $derived(fork ? 126 : 70);
  const width = 610;
  const muted = 'var(--palette-muted)', included = 'var(--color-info)', covered = 'var(--color-attention)';
  const color = (i: number) => i <= first || i > last ? muted : i <= saved ? covered : included;
  const y = (i: number) => !i && fork ? 39 : bottom;
  const xs = $derived.by(() => {
    const left = points.length === 2 ? 134 : 78, right = local ? 451 : 535;
    if (points.length === 1) return [right];
    const weights: number[] = points.map((point,i) => !i ? 0 : point.gap ? 1.55 : 1);
    const step = (right - left) / weights.reduce((sum,w) => sum+w,0);
    let x = left;
    return weights.map(w => x += w*step);
  });
  function path(i: number) {
    const a = xs[i-1], b = xs[i];
    if (!fork || i !== 1) return `M${a} ${bottom}H${b}`;
    const bend = Math.min(70, (b-a)/(points[i].gap ? 5 : 2));
    return `M${a} 39C${a+bend} 39 ${a+bend} ${bottom} ${a+2*bend} ${bottom}H${b}`;
  }
  function label(i: number) {
    if (!i && fork) return 'Branch split';
    if (i === first) return local ? 'HEAD' : 'Start after';
    if (i === saved) return 'Last saved';
    const head = i === points.length-1;
    return i === last ? (head ? 'End · HEAD' : 'End') : head ? 'HEAD' : '';
  }
</script>

<div class="graph">
  <div class="scroll">
    <div class="chart">
      <svg viewBox="0 0 {width} {bottom+50}" aria-hidden="true">
        {#if fork}
          <path d="M23 39H535" stroke={muted}/>
          <circle cx="535" cy="39" r="4" stroke={muted} fill="var(--color-inspection)"/>
          <text x="572" y="44" fill="var(--color-text-secondary)">{graph.target.length > 8 ? graph.target.slice(0,7)+'…' : graph.target}<title>{graph.target}</title></text>
        {/if}
        <text class="name" x={fork ? 354 : 305} y={bottom-45} fill={included}>{branch.length > 34 ? branch.slice(0,17)+'…'+branch.slice(-16) : branch}<title>{branch}</title></text>
        {#each points as point,i}
          {#if i}<path d={path(i)} stroke={color(i)}/>{/if}
          {#if point.gap}
            {@const mid = (xs[i-1]+xs[i])/2}
            <rect x={mid-14} y={bottom-4} width="28" height="8" fill="var(--color-inspection)"/>
            {#each [-8,0,8] as dx}<circle cx={mid+dx} cy={bottom} r="2" fill={color(i)}/>{/each}
            <text class="hash" x={mid} y={bottom+29} fill={color(i) === muted ? 'var(--color-text-secondary)' : color(i)}>+{point.gap}</text>
          {/if}
        {/each}
        {#each points as point,i}
          {@const active = i === first}
          {@const ink = active ? 'currentColor' : color(i)}
          {#if i === saved}
            <path d="M{xs[i]} {bottom-9}l9 9 -9 9 -9 -9Z" fill={covered}/>
          {:else}
            <circle cx={xs[i]} cy={y(i)} r={active ? 7 : 5} stroke={ink} fill={active || ink === muted ? 'var(--color-inspection)' : ink}/>
          {/if}
          <text class="mark" x={xs[i]} y={y(i)-18} fill={ink === muted ? 'var(--color-text-secondary)' : ink}>{label(i)}</text>
          <text class="hash" x={xs[i]} y={y(i)+29} fill={active ? 'currentColor' : 'var(--color-text-secondary)'}>{short(point.hash)}</text>
        {/each}
        {#if local}
          <path d="M460 {bottom}H548" stroke={included} stroke-dasharray="5 5"/>
          <rect x="548" y={bottom-6} width="12" height="12" rx="3" stroke={included} stroke-width="2" fill="none"/>
          <text class="mark" x="554" y={bottom+29} fill={included}>Local edits</text>
        {/if}
      </svg>
      {#each points as point,i}
        {#if !local && i > saved}
          <button {disabled} title={point.subject} aria-label="{short(point.hash)} · {point.subject}"
            style:left="{xs[i]/width*100}%" style:top="{y(i)/(bottom+50)*100}%" onclick={() => pick(point)}></button>
          {#if point.gap}
            <button {disabled} class="gap" aria-label="Browse {point.gap} more commits" title="Browse commits"
              style:left="{(xs[i-1]+xs[i])/2/width*100}%" style:top="{bottom/(bottom+50)*100}%" onclick={browse}></button>
          {/if}
        {/if}
      {/each}
    </div>
  </div>
  <div class="legend">
    <span class="start">Starting point</span>
    {#if prior}<span style:--ink={covered}>Already covered</span>{/if}
    <span class:local style:--ink={included}>{prior ? 'New changes' : 'Included'}</span>
    {#if first || last < points.length - 1}<span style:--ink={muted}>Not included</span>{/if}
  </div>
</div>

<style>
  .graph { background:var(--color-inspection); padding-block:var(--space-2) var(--space-4); }
  .scroll { overflow-x:auto; }
  .chart { width:90%; min-width:35rem; margin:auto; position:relative; }
  svg { display:block; width:100%; text-anchor:middle; font-size:13px; }
  path[stroke] { stroke-width:2.5; fill:none; }
  circle { stroke-width:2; }
  .name,.mark { font-weight:600; }
  .name { font-size:15px; }
  .hash { font-size:12px; }
  button { position:absolute; border:0; transform:translate(-50%,-50%); background:none; width:11%; height:3.75rem; border-radius:var(--radius-sm); }
  button.gap { width:6%; }
  button:enabled:hover { background:var(--color-hover); }
  .legend,span { display:flex; align-items:center; justify-content:center; gap:var(--space-3); }
  .legend { flex-wrap:wrap; gap:var(--space-5); font-size:var(--text-description); color:var(--color-text-secondary); padding-inline:var(--space-3); }
  span::before { content:''; width:1.25rem; border-top:3px solid var(--ink); }
  .local::before { border-style:dashed none none; }
  .start::before { width:.65rem; height:.65rem; border:2px solid var(--color-text-primary); border-radius:50%; }
</style>
