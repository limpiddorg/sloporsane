export interface PreviewFile {
  path: string;
  screenshot?: () => Promise<string>;
}

export interface TurnPreview {
  files: PreviewFile[];
  index: number;
  trigger: HTMLElement;
}

// Keep lazy journal reads with their thumbnail, never turn an image ID into a workspace path.
const screenshots = new WeakMap<HTMLElement, () => Promise<string>>();
export function registerScreenshot(node: HTMLElement, load: () => Promise<string>) {
  screenshots.set(node, load);
  return { destroy: () => screenshots.delete(node) };
}

// Snapshot the rendered controls, not raw Markdown or hidden Activity results. Match by
// element so two mentions of the same path can open at different positions.
export function turnPreview(conversation: HTMLElement, trigger: HTMLElement): TurnPreview {
  const turn = trigger.closest<HTMLElement>('[data-preview-turn]')?.dataset.previewTurn;
  const selected = trigger.closest<HTMLElement>('[data-desktop-preview]') ?? trigger;
  const controls = turn ? [...conversation.querySelectorAll<HTMLElement>(
    `[data-preview-turn="${CSS.escape(turn)}"] :is([data-workspace-preview], [data-desktop-preview])`
  )].filter(node => node.closest<HTMLElement>('[data-preview-turn]')?.dataset.previewTurn === turn) : [selected];
  const files = controls.map(node => node.dataset.workspacePreview !== undefined
    ? { path: node.dataset.workspacePreview }
    : { path: 'Desktop screenshot.png', screenshot: screenshots.get(node) ?? unavailable });
  return { files, index: controls.indexOf(selected), trigger };
}

async function unavailable(): Promise<string> { throw new Error('Shared screenshot unavailable.'); }
