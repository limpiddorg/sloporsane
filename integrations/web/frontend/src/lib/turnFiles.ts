export interface PreviewFile {
  path: string;
  imageSource?: () => Promise<string>;
  desktop?: boolean;
}

export interface TurnPreview {
  files: PreviewFile[];
  index: number;
  trigger: HTMLElement;
}

// Keep lazy reads with the control, including controls not yet in view.
export const imageFiles = new WeakMap<HTMLElement, PreviewFile>();
export function registerScreenshot(node: HTMLElement, load: () => Promise<string>) {
  imageFiles.set(node, { path: 'Desktop screenshot.png', imageSource: load, desktop: true });
  return { destroy: () => imageFiles.delete(node) };
}

// Snapshot the rendered controls, not raw Markdown or hidden Activity results. Match by
// element so two mentions of the same path can open at different positions.
export function turnPreview(conversation: HTMLElement, trigger: HTMLElement): TurnPreview {
  const turn = trigger.closest<HTMLElement>('[data-preview-turn]')?.dataset.previewTurn;
  const selected = trigger.closest<HTMLElement>('[data-desktop-preview]') ?? trigger;
  const controls = turn ? [...conversation.querySelectorAll<HTMLElement>(
    `[data-preview-turn="${CSS.escape(turn)}"] :is([data-workspace-preview], [data-desktop-preview], [data-attachment])`
  )].filter(node => node.closest<HTMLElement>('[data-preview-turn]')?.dataset.previewTurn === turn) : [selected];
  const files = controls.map(node => imageFiles.get(node) ?? { path: node.dataset.workspacePreview ?? node.dataset.name ?? 'Image.png' });
  return { files, index: controls.indexOf(selected), trigger };
}
