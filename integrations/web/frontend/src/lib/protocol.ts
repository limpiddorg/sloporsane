// Shared presentation types. Daemon transport and session state live in daemon.ts.
export type Mode = 'sane' | 'slop';
export type MemoryMode = 'off' | 'read_only' | 'read_write';

export interface ChangesView {
  snapshot: string | null; initial_directories: string[]; ancestors: string[];
  files: { path: string; added: boolean; removed: boolean;
    target: { step: number; substep: number; diff: number } | null }[];
}
export interface DirectoryView {
  snapshot: string; path: string; entries: { name: string; directory: boolean }[]; hidden: number;
}
