import type { TriggerTimerProgress } from './types';

export const presets = [60, 300, 900, 3600];

export function clock(seconds: number) {
  const fields = [Math.floor(seconds / 60) % 60, seconds % 60];
  if (seconds >= 3600) fields.unshift(Math.floor(seconds / 3600));
  return fields.map(field => String(field).padStart(2, '0')).join(':');
}

export function durationLabel(seconds: number) {
  if (seconds === 3600) return '1 hour';
  if (seconds % 3600 === 0) return `${seconds / 3600} hr`;
  if (seconds % 60 === 0) return `${seconds / 60} min`;
  return seconds < 60 ? `${seconds} sec` : clock(seconds);
}

// Both timestamps come from the daemon. Only elapsed time since receipt is local.
export function remainingSeconds(timer: TriggerTimerProgress, elapsedMs: number) {
  if (timer.satisfied) return 0;
  return Math.max(0, Math.min(timer.durationSeconds, Math.ceil((timer.deadlineMs - timer.serverNowMs - elapsedMs) / 1000)));
}
