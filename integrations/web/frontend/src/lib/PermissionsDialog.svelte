<script lang="ts">
  import { untrack } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import { appear } from './ui/motion';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, info, onclose }: { connection: DaemonConnection; info: Payload; onclose: () => void } = $props();
  const initial = untrack(() => info);
  let mode = $state(initial.permission_mode ?? 'ask');
  let confidence = $state<number | undefined>(initial.permission_confidence ?? 80);
  let config = $state({ protocol: initial.permission_model?.protocol ?? 'typesafe',
    endpoint: initial.permission_model?.endpoint ?? 'https://openrouter.ai/api/alpha/decisions',
    model: initial.permission_model?.model ?? 'typesafe/jev-1.13' });
  const saved = untrack(() => ({ ...config }));
  const hasKey = !!(initial.permission_model?.has_key ?? initial.has_permission_key);
  const supported = initial.permission_check_version === 1;
  let key = $state(''), busy = $state(false), error = $state('');
  let editing = $state(false);
  let fields = $state(false), modelError = $state('');
  let candidate = $state(untrack(() => ({ ...config }))), candidateKey = $state('');
  let reuse = $derived(hasKey && config.protocol === saved.protocol && config.endpoint === saved.endpoint);
  function close() { key = candidateKey = ''; onclose(); }
  function change() { candidate = { ...config }; candidateKey = key; editing = true; fields = false; modelError = ''; }
  function useModel() {
    try { const url = new URL(candidate.endpoint.trim()); if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) throw new Error(); }
    catch { modelError = 'Use a complete HTTP(S) endpoint without credentials, query or fragment.'; return; }
    config = { ...candidate, endpoint: candidate.endpoint.trim(), model: candidate.model.trim() }; key = candidateKey; candidateKey = ''; editing = false;
  }
  async function save(value = mode) {
    if (busy) return;
    if (value === 'auto' && (!supported || !Number.isInteger(confidence) || confidence! < 0 || confidence! > 100)) {
      error = 'Enter a whole percentage between 0 and 100. AI Check requires daemon check version 1.'; return;
    }
    if (value === 'auto' && confidence && !(key || reuse)) { change(); return; }
    error = ''; busy = true;
    try {
      await connection.request('permissions.select', { mode: value, key: value === 'auto' ? key : '',
        ...(value === 'auto' ? { confidence, check_version: 1, model_config: { ...config } } : {}) });
      close();
    } catch (failure) { error = String(failure); }
    finally { busy = false; }
  }
</script>
<FeatureDialog title="Permissions" {busy} anchored onclose={close}>
  <fieldset class="policies" aria-label="Permission policy" disabled={busy}>
    {#each [{ id: 'ask', label: 'Ask before' }, { id: 'auto', label: 'AI Check' }, { id: 'danger', label: 'Danger' }] as policy}
      <label class="policy {policy.id}" class:selected={mode === policy.id}><input type="radio" name="permission-policy" value={policy.id} bind:group={mode} /><span>{policy.label}</span></label>
    {/each}
  </fieldset>
  {#if error}<p role="alert">{error}</p>{/if}
  {#key mode}<div class="policy-details" in:appear>
  {#if mode === 'auto'}
    {#if !supported}<p role="alert">Update and restart the daemon to configure AI Check probabilities and models.</p>{:else}
      <div class="threshold"><label for="allow-probability">Minimum allow probability</label><output for="allow-probability">{confidence}%</output>
        <input id="allow-probability" aria-label="Minimum allow probability (%)" type="range" min="0" max="100" step="1" bind:value={confidence} disabled={busy} />
        <span class="secondary">0% · No checks</span><span class="secondary">100% · Required score</span>
      </div>
      <div class="model-row"><div>{#if key || reuse}<p>API: {config.protocol === 'openai_decisions' ? 'OpenAI Decisions' : 'TypeSafe'}</p><p class="secondary">Model: {config.model}</p>{:else}<p class="secondary">Choose a decision model</p>{/if}</div><Button disabled={busy} onclick={change}>Change model</Button></div>
      <p class="secondary">Estimates, not safety guarantees. Model scores are not equally calibrated. Sane and review restrictions always apply.</p>
    {/if}
   {:else if mode === 'danger'}<p role="alert">No permission checks. Actions can delete files. Prefer AI Check if unsure. Sane restrictions still apply.</p>
  {:else}<p>You will be asked before commands with side effects.</p>{/if}
  </div>{/key}
  {#snippet actions()}<Button disabled={busy || (mode === 'auto' && !supported)} onclick={() => save()}>{mode === 'auto' ? 'Save' : 'Select policy'}</Button>{/snippet}
</FeatureDialog>
{#if editing}
  <FeatureDialog title="Change decision model" onclose={() => { candidateKey = ''; editing = false; }} onescape={() => { candidateKey = ''; if (fields) fields = false; else editing = false; }}>
    {#if modelError}<p role="alert">{modelError}</p>{/if}
    {#if !fields}<label>API<select aria-label="API" bind:value={candidate.protocol} onchange={event => { candidate.protocol = event.currentTarget.value; candidate.endpoint = candidate.protocol === config.protocol ? config.endpoint : candidate.protocol === 'openai_decisions' ? 'https://api.openai.com/v1/decisions' : 'https://api.typesafe.ai/v1/systemone'; candidate.model = candidate.protocol === config.protocol ? config.model : ''; candidateKey = ''; }}>
      <option value="openai_decisions">OpenAI Decisions</option><option value="typesafe">TypeSafe</option>
    </select></label>
    {:else}
    <label>Endpoint URL<input type="url" bind:value={candidate.endpoint} /></label>
    <label>Model ID<input bind:value={candidate.model} /></label>
    <label>API key<input type="password" autocomplete="off" bind:value={candidateKey} /></label>
     <p class="secondary">Leave the key blank to reuse it for the same API and endpoint. Changes apply only after Save.</p>
    {/if}
    {#snippet actions()}{#if fields}<Button disabled={!candidate.endpoint.trim() || !candidate.model.trim()} onclick={useModel}>Use model</Button>{:else}<Button onclick={() => fields = true}>Continue</Button>{/if}{/snippet}
  </FeatureDialog>
{/if}
<style>
  .policies { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-4); border: 0; padding: 0; margin: 0; }
  .policies .policy { display: flex; justify-content: center; align-items: center; gap: var(--space-2); min-height: var(--touch-target); padding: var(--space-3) var(--space-2); border: 1px solid transparent; border-radius: var(--radius-sm); background: var(--color-control); cursor: pointer; color: var(--policy-color); transition: background-color calc(var(--button-hover-duration) * var(--effective-motion)) var(--button-interaction-ease), border-color calc(var(--focus-transition-duration) * var(--effective-motion)) var(--focus-transition-ease); }
  .policy-details { display: grid; gap: var(--space-4); }
  .ask { --policy-color: var(--color-attention); } .auto { --policy-color: var(--color-success); } .danger { --policy-color: var(--color-error); }
  .policy.selected { border-color: var(--policy-color); background: color-mix(in srgb, var(--policy-color) 10%, var(--color-surface)); }
  .policy input { position: absolute; opacity: 0; width: 1px; }
  .policy:has(:focus-visible) { outline: var(--focus-ring-width) solid var(--border-focus); outline-offset: 2px; }
  .threshold { display: grid; grid-template-columns: 1fr auto; align-items: center; gap: var(--space-2); }
  .threshold input { grid-column: 1 / -1; accent-color: var(--color-success); }
  .threshold output { color: var(--color-success); font-size: var(--text-section); font-variant-numeric: tabular-nums; text-align: right; }
  .threshold > span:last-child { text-align: right; }
  .model-row { display: flex; justify-content: space-between; align-items: center; gap: var(--space-3); }
</style>
