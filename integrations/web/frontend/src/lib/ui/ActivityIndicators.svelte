<script lang="ts">
  let { kinds }: { kinds: string[] } = $props();
  const roles = [
    { kind: 'tools', label: 'Tools' }, { kind: 'reasoning', label: 'Reasoning' },
    { kind: 'read', label: 'Reads' }, { kind: 'skill', label: 'Skills' },
    { kind: 'memory', label: 'Memory' }, { kind: 'refused', label: 'Refused actions' },
  ];
</script>
<span class="activity-indicators" aria-hidden="true">
  {#each roles.filter(role => kinds.includes(role.kind)) as role}
    <span class="activity-dot" data-kind={role.kind} title={role.label}></span>
  {/each}
</span>
