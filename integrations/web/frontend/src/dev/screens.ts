// Development-only snapshots. This transport never creates a WebSocket or executes work.
import examples from 'virtual:sos-screens';
import { DaemonConnection, emptyState } from '../lib/daemon';
import type { LiveState, Payload, RecordMessage } from '../lib/daemon';
import { activityKinds } from '../lib/activity';

export const screens = [
  { id: 'home', title: 'Home · Sane / Slop' },
  ...examples.map(example => ({ id: example.id, title: example.title })),
  { id: 'activity', title: 'Activity · all kinds' },
  { id: 'diff', title: 'Code · Diff' }, { id: 'diff-review', title: 'Code · Diff with review' },
  { id: 'permission', title: 'Permission request' }, { id: 'question', title: 'Question' },
  { id: 'auto-plan', title: 'Auto plan paused' }, { id: 'archive', title: 'Historical implementation' },
  { id: 'restoring', title: 'Restoring history' }, { id: 'disconnected', title: 'Disconnected' },
  { id: 'permissions', title: 'Permissions · AI Check' },
  { id: 'providers', title: 'Providers · Connect / custom' },
  { id: 'provider-auth', title: 'Providers · Authorization' },
  { id: 'models', title: 'Models · Catalog / context' },
  { id: 'models-empty', title: 'Models · Empty catalog' },
  { id: 'models-error', title: 'Models · Partial failure' },
  { id: 'mcps', title: 'MCP · Connections / trust / token' },
  { id: 'mcp-auth', title: 'MCP · Authorization' },
  { id: 'resume', title: 'Sessions · Resume / preview' },
  { id: 'btw', title: 'BTW · Side conversations' },
  { id: 'worktrees', title: 'Worktrees · Select / create' },
  { id: 'attachment-text', title: 'Attachments · Pasted text' },
  { id: 'attachment-image', title: 'Attachments · Image' },
  { id: 'queue', title: 'Composer · Pending message' },
  { id: 'retry', title: 'Execution · Retry' },
  { id: 'compaction', title: 'Conversation · Compaction' },
  { id: 'recap', title: 'Conversation · Recap' },
  { id: 'wait', title: 'Activity · Wait status' },
  { id: 'update-offer', title: 'Update · Available / confirmation' },
  { id: 'update-progress', title: 'Update · Preparing image' },
  { id: 'update-ready', title: 'Update · Ready to reload' },
  { id: 'update-failed', title: 'Update · Failed' },
];

const providers: Payload[] = [
  { id: 'openai', name: 'OpenAI', connected: true, auth_method: 'device' },
  { id: 'openrouter', name: 'OpenRouter', connected: false, auth_method: null },
  { id: 'custom-preview', name: 'Local development', connected: true, custom: true, base_url: 'http://127.0.0.1:8001/v1' },
];
const mcpServers: Payload[] = [
  { name: 'docs', scope: 'Workspace', identity: 'preview-docs', trusted: true, state: 'connected', tool_count: 4,
    config: { url: 'https://docs.example.invalid/mcp', enabled: true } },
  { name: 'local-tools', scope: 'Workspace', identity: 'preview-local', trusted: false, state: 'disconnected',
    config: { command: 'preview-mcp-server', args: ['--read-only'], enabled: false } },
  { name: 'private-api', scope: 'Global', identity: 'preview-token', trusted: true, state: 'disconnected',
    config: { url: 'https://private.example.invalid/mcp', authentication: 'token', enabled: false } },
  { name: 'team-oauth', scope: 'Global', identity: 'preview-oauth', trusted: true, state: 'disconnected',
    config: { url: 'https://team.example.invalid/mcp', authentication: 'oauth', enabled: false } },
];
const authorization = { url: 'https://authorization.example.invalid/preview',
  instructions: 'Synthetic authorization screen. This link is not a real provider. Do not enter credentials.' };

function records(items: Payload[], prefix: string): RecordMessage[] {
  return items.map((item, index) => ({ ...item, id: item.id ?? `${prefix}-${index}`, content: item.content ?? [],
    ...(item.activities ? { kinds: activityKinds(item.activities) } : {}),
  } as RecordMessage));
}
function implementation(value: Payload | null) {
  if (!value) return null;
  value.revision ??= 1;
  for (const [stepIndex, step] of value.steps.entries()) {
    step.validation ??= { started: false, activity: [] };
    for (const [partIndex, part] of [step.whole, ...step.substeps, step.validation].entries()) {
      part.activity = records(part.activity ?? [], `step-${stepIndex}-${partIndex}`);
      for (const diff of part.diffs ?? []) {
        diff.before ??= 'No before snapshot is available in this synthetic example.';
        diff.explanation ??= diff.hunk_explanations?.join('\n\n') ?? '';
      }
    }
  }
  return value;
}
function snapshot(id: string): LiveState {
  const source = examples.find(item => item.id === (id === 'archive' ? 'sane-completed' : id === 'activity' ? 'overview' : id.startsWith('diff') ? 'sane-review' : id));
  const example = source ? structuredClone(source) : null;
  const state = emptyState();
  state.connected = true;
  state.info = { provider: 'openai', model: 'Preview model', reasoning: 'medium', permission_mode: 'ask', workspace: '/preview/search',
    skills: [{ name: 'check-api', source: 'workspace', description: 'Check HTTP routes in a source directory.',
      'argument-hint': '[directory] [note]', arguments: ['directory', 'note'],
      'argument-descriptions': { directory: 'Directory containing the routes.', note: 'Additional guidance.' }, metadata: { example: 'src/http' } },
      { name: 'release', source: 'user', description: 'Check CI and publish the next release.' }],
    memoryMode: 'off', permission_check_version: 1, permission_confidence: 80, subsessions_enabled: true, max_subsession_depth: 1,
    permission_model: { protocol: 'typesafe', endpoint: 'https://api.typesafe.ai/v1/systemone', model: 'Preview decision model', has_key: true } };
  state.sessions = examples.map((item, index) => ({ id: item.id, title: item.title, mode: item.mode,
    workspace: index % 3 ? '/preview/search' : '/preview/another-project', updatedAt: Date.UTC(2026, 0, 15, 14, 30) - index * 3600000 }));
  if (example) {
    state.session = { id, title: example.title, mode: example.mode };
    state.info = { ...state.info, ...example.info, implementation_view: !!(example.implementation || example.info.implementation_plan) };
    state.messages = records(example.messages, id);
    state.implementation = implementation(example.implementation);
    state.versions = example.versions.map(implementation);
    state.review = { records: records(example.review, 'review'), step: 0, status: 'completed', error: '' };
    state.running = example.status === 'Running';
  }
  if (id === 'archive') state.info.implementation_archive = true;
  if (id === 'slop-long') state.info = { ...state.info, last_turn_used_context: 171658, total_context: 280000 };
  if (id === 'activity') {
    state.messages = [{ id: 'activity-request', role: 'user', metadata: { invoked_skills: ['check-api'] },
      content: [{ type: 'text', text: '/check-api /search' }] },
      { id: 'activity-all', role: 'activity', content: [], count: 6, activities: [
      { kind: 'reasoning', text: 'Inspect the existing search behavior before changing it.' },
      { kind: 'tool', toolName: 'read', arguments: { filePath: '/preview/search/src/search.py' }, result: { isError: false } },
      { kind: 'tool', toolName: 'grep', arguments: { pattern: 'max_results', path: '/preview/search' }, result: { output: 'src/search.py:12: max_results = 100' } },
      { kind: 'tool', toolName: 'skill', arguments: { name: 'check-api' }, result: { output: 'Synthetic skill instructions. No permissions granted.' } },
      { kind: 'tool', toolName: 'bash', arguments: { mainCommand: 'python', command: 'python -m unittest' }, result: { output: 'Synthetic test output\n' + 'test_search ... ok\n'.repeat(40), metadata: { exit: 0, permissions: [{ decision: 'ai_accepted', confidence: 1 }] } } },
      { kind: 'tool', toolName: 'bash', arguments: { mainCommand: 'git', command: 'git status' }, result: { isError: true, output: 'Sample refusal. No command was executed.', metadata: { refused_message_id: 'preview-refusal', permissions: [{ decision: 'ai_refused', confidence: 0.62 }] } } },
    ] }];
    state.info.objective_plan_turns = [];
  }
  if (id === 'restoring') { state.restoring = true; state.recovery = 'restoring'; }
  if (id === 'disconnected') { state.connected = false; state.recovery = 'lost'; }
  if (id === 'auto-plan') state.info = { ...state.info, implementation_view: true, auto_plan_pending: true, auto_plan_error: 'Sample interruption. No construction has started.' };
  if (id === 'permission') {
    state.running = true;
    state.permission = { permissionId: 'preview-permission', tool: 'bash', permission: 'Run the focused search tests?', arguments: { command: 'python -m unittest tests.test_search' }, always: ['python -m unittest'] };
  }
  if (id === 'question') {
    state.running = true;
    state.question = { questionId: 'preview-question', question: 'How should an empty query behave?', options: ['Return no results', 'Return all results up to the limit'] };
  }
  if (id === 'permissions') state.info.permission_mode = 'auto';
  if (id === 'provider-auth') state.providerAuth = { ...authorization, authId: 'preview-auth', method: 'device' };
  if (id === 'mcp-auth') state.mcpAuth = { ...authorization, name: 'team-oauth', identity: 'preview-oauth' };
  if (['btw', 'queue', 'retry', 'compaction', 'recap', 'wait', 'worktrees'].includes(id)) {
    state.session = { id: `preview-${id}`, title: 'Search behavior', mode: 'slop' };
    state.messages = records([
      { role: 'user', metadata: { mode: 'slop' }, content: [{ type: 'text', text: 'Keep search results bounded and explain the empty-query behavior.' }] },
      { role: 'assistant', content: [{ type: 'text', text: 'The result limit and empty-query behavior can be handled independently.' }] },
    ], id);
  }
  if (id === 'btw') {
    for (const [index, status] of ['completed', 'running', 'failed'].entries()) {
      const branchId = `btw-${index + 1}`;
      state.threads[branchId] = { branch: { id: branchId, anchor: state.messages[1].id, status,
        error: status === 'failed' ? 'Synthetic provider failure. The principal conversation is unchanged.' : '' },
        records: records([
          { role: 'user', content: [{ type: 'text', text: 'Why should an empty query return no results?' }] },
          ...(status === 'completed' ? [{ role: 'assistant', content: [{ type: 'text', text: 'It avoids an accidental full listing.\n\nThe principal task remains unchanged; this is a **read-only side discussion**.' }] }] : []),
        ], branchId) };
    }
  }
  if (['queue', 'retry', 'wait'].includes(id)) { state.running = true; state.startedAt = Date.now() - 23000; }
  if (id === 'retry') state.retry = { attempt: 2, limit: 3, error: 'The preview provider is temporarily unavailable.', until: Date.now() + 30000 };
  if (id === 'compaction') state.summary = { kind: 'compaction', attempt: 2, limit: 3 };
  if (id === 'recap') state.messages.push({ id: 'preview-recap', role: 'assistant', recap: true,
    content: [{ type: 'text', text: '## Where we are\n\nSearch results are bounded. The empty-query decision still needs your review.\n\n## Next\n\nInspect the captured changes before human validation.' }] });
  if (id === 'wait') state.messages.push({ id: 'preview-wait', role: 'assistant', content: [{ type: 'tool_call', callId: 'preview-ci', toolName: 'wait',
    arguments: { status: 'Waiting for CI completion', mainCommand: 'gh', command: 'gh run watch 123 --exit-status' } }] });
  return state;
}

export class ScreenConnection extends DaemonConnection {
  private current: string;
  private servers = structuredClone(mcpServers);
  private memories = [
    { id: 'preview-ranking', scope: 'repository', title: 'Search ranking', description: 'Rank all matches before limiting results.',
      date: '2026-06-15T12:00:00Z', sourceSession: 'Search results', content: 'Rank all matches by relevance, then take the first ten. Break ties by path, then by line number.' },
  ];
  constructor(private notify: (state: LiveState) => void, id: string) { super(notify); this.current = id; }
  private show() { this.notify({ ...this.state }); }
  override connect() { this.state = snapshot(this.current); this.show(); }
  override close() {} // No socket, requests, timers or retained integration.
  override async hostUpdate(type: string) {
    if (!this.current.startsWith('update-')) return { enabled: false, phase: 'idle' };
    if (type === 'update.start') throw new Error('Preview only. No installation was started.');
    return { enabled: true, current: this.current === 'update-ready' ? 'v1.0.1' : 'v1.0.0', available: 'v1.0.1', offerId: 'preview-update',
      phase: ({ 'update-progress': 'pulling-image', 'update-ready': 'completed', 'update-failed': 'failed' } as Record<string, string>)[this.current] || 'idle',
      error: this.current === 'update-failed' ? 'Synthetic image preparation failure. Current SOS instances were not stopped.' : undefined };
  }
  override release() { this.state.connected = false; this.show(); }
  override async request(type: string, fields: Payload = {}): Promise<Payload> {
    if (type === 'session.list') return { sessions: this.state.sessions };
    if (type === 'memory.set') {
      this.state.info = { ...this.state.info, memoryMode: fields.memoryMode };
      this.show(); return { type: 'memory.updated', info: this.state.info };
    }
    if (type === 'memory.list') return { type: 'memory.listed', scope: fields.scope,
      memories: this.memories.filter(item => item.scope === fields.scope).map(({ content, ...summary }) => summary) };
    if (type === 'memory.read') return { type: 'memory.detail', memory: this.memories.find(item => item.id === fields.id) };
    if (type === 'memory.update') {
      this.memories = this.memories.map(item => item.id === fields.id ? { ...item, ...fields } : item);
      return { type: 'memory.saved', memory: this.memories.find(item => item.id === fields.id) };
    }
    if (type === 'memory.delete') {
      this.memories = this.memories.filter(item => item.id !== fields.id);
      return { type: 'memory.deleted', id: fields.id };
    }
    if (type === 'subsessions.configure') {
      const info = this.state.info;
      this.state.info = { ...info, subsessions_enabled: fields.enabled ?? info.subsessions_enabled,
        max_subsession_depth: fields.max_depth ?? info.max_subsession_depth };
      this.show(); return { type: 'subsessions.configured', info: this.state.info };
    }
    if (type === 'session.attach' || type === 'session.new') {
      this.current = fields.sessionId ?? 'home'; this.connect(); return { type: 'session.attached' };
    }
    if (type === 'session.history') return { records: this.state.messages, header: { page: this.state.page } };
    if (type === 'session.preview') return { text: 'Bound search results without changing the existing ordering. Explain how empty queries are handled, then run the focused tests.' };
    if (type === 'provider.list') return { providers, custom_provider_api_types: ['chat_completions', 'responses'] };
    if (type === 'auth.start') {
      const event = { type: 'auth.started', ...authorization, authId: 'preview-auth' };
      this.state.providerAuth = event; this.show(); return event;
    }
    if (type === 'auth.poll') return { type: 'auth.pending' };
    if (type === 'auth.cancel') { this.state.providerAuth = null; this.show(); return { type: 'auth.cancelled' }; }
    if (type === 'mcp.cancel') return { type: 'mcp.cancelled' };
    if (type === 'mcp.oauth_poll') return { type: 'mcp.oauth_pending' };
    if (type === 'mcp.oauth_start') return { type: 'mcp.oauth_started', ...authorization };
    if (['mcp.list', 'mcp.connect', 'mcp.disconnect', 'mcp.enable', 'mcp.trust', 'mcp.token'].includes(type)) {
      const server = this.servers.find(item => item.name === fields.name && item.identity === fields.identity);
      if (server) {
        if (type === 'mcp.trust') server.trusted = true;
        if (type === 'mcp.token') server.state = 'connected';
        if (type === 'mcp.connect' && server.state !== 'connected') server.state = server.config.authentication ? 'needs_auth' : 'connected';
        if (type === 'mcp.disconnect') server.state = 'disconnected';
        if (type === 'mcp.enable') server.config.enabled = fields.enabled;
        server.tool_count = server.state === 'connected' ? 4 : 0;
      }
      return { type: 'mcp.listed', servers: structuredClone(this.servers) };
    }
    if (type === 'btw.list') return { branches: Object.values(this.state.threads).map(thread => thread.branch) };
    if (type === 'workspace.info') return { workspace: '/preview/search', repository: 'search', branch: 'refs/heads/main' };
    if (type === 'workspace.browse') return { path: fields.path, parent: fields.path.slice(0, fields.path.lastIndexOf('/')) || '/', folders: ['docs'], files: ['README.md'] };
    if (type === 'worktree.list') return { type: 'worktree.listed', worktrees: [
      { path: '/preview/search', branch: 'refs/heads/main', current: true, primary: true, deletable: false },
      { path: '/preview/workspaces/search-ui', branch: 'refs/heads/sos/search-ui', selectable: true },
      { path: '/preview/workspaces/search-api', branch: 'refs/heads/sos/search-api', opened: true, selectable: true },
    ] };
    if (type === 'worktree.sizes') return { sizes: { '/preview/search': 3200000000, '/preview/workspaces/search-ui': 920000000, '/preview/workspaces/search-api': 4100000000 } };
    if (type === 'worktree.preview') return { type: 'worktree.previewed', targets: fields.paths.map((path: string) => ({ path, branch: 'sos/' + path.split('/').pop() })),
      primary: { path: '/preview/search', branch: 'main' }, confirmation: 'preview',
      conversations: [{ id: 'preview', title: 'Search layout', current: false, running: false, remove: false }], requiresLoss: false };
    if (type === 'session.activities' || type === 'session.activity_detail') {
      const group = this.state.messages.find(item => item.id === fields.groupId);
      if (!group?.activities) throw new Error('No recorded detail in this example.');
      return { records: [{ activities: type === 'session.activities' ? group.activities : [group.activities[fields.activityIndex]] }] };
    }
    if (type === 'implementation.history') return { implementations: this.state.versions };
    if (type === 'implementation.directory') return { tree: fields.tree, path: fields.path, entries: examples.find(item => item.id === this.state.info.discussion_id)?.directories[fields.path] ?? [] };
    if (type === 'model.list') return { models: this.current === 'models-empty' ? [] : [
      ...['Preview model', 'Preview compact', 'Preview reasoning'].map(model => ({ provider: 'openai', model, auth_method: 'device', max_context: 280000 })),
      { provider: 'custom-preview', provider_name: 'Local development', model: 'local-search-model', max_context: 65536 },
    ], errors: this.current === 'models-error' ? [{ provider: 'OpenRouter', error: 'Synthetic catalog timeout. Other providers remain available.' }] : [] };
    if (type === 'model.select') { this.state.info = { ...this.state.info, model: fields.model }; this.show(); return { type: 'model.selected' }; }
    if (type === 'reasoning.list') {
      const levels = ['low', 'medium', 'high'];
      this.state.info = { ...this.state.info, reasoning_levels: levels }; this.show(); return { type: 'reasoning.listed', levels };
    }
    if (type === 'reasoning.set') { this.state.info = { ...this.state.info, reasoning: fields.reasoning }; this.show(); return { type: 'reasoning.updated' }; }
    if (type === 'mode.set') { if (this.state.session) this.state.session = { ...this.state.session, mode: fields.mode }; this.show(); return { type: 'mode.updated', mode: fields.mode }; }
    throw new Error('Preview only. No action was executed; no credentials or messages were sent.');
  }
}
