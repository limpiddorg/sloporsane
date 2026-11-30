import type { ActivityDetail, PreviewState } from './protocol';

export interface ReadingPosition { top: number; following: boolean }

// Page lifetime only. Never serialize this object into protocol messages or storage.
export class WorkspaceMemory {
  drafts = $state<Record<string, string>>({});
  drawers = $state<Record<string, boolean>>({});
  details = $state<Record<string, ActivityDetail[]>>({});
  reading = new Map<string, ReadingPosition>();

  seed(state: PreviewState) {
    if (state.draft && !(state.draft.key in this.drafts)) this.drafts[state.draft.key] = state.draft.seed;
  }

  clear() {
    this.drafts = {};
    this.drawers = {};
    this.details = {};
    this.reading.clear();
  }
}
