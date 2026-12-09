import type { Payload } from './daemon';

export function aggregateModelCalls(calls: (Payload | null | undefined)[]) {
  let output_tokens = 0, duration_ms = 0;
  for (const call of calls) {
    // Missing measurements are not zero-token calls. Keep each token/time pair
    // together, and never substitute elapsed execution or tool time.
    if (typeof call?.output_tokens !== 'number' || !Number.isFinite(call.output_tokens) || call.output_tokens < 0 ||
        typeof call.duration_ms !== 'number' || !Number.isFinite(call.duration_ms) || call.duration_ms <= 0) continue;
    output_tokens += call.output_tokens; duration_ms += call.duration_ms;
  }
  return duration_ms > 0 && Number.isFinite(output_tokens) && Number.isFinite(duration_ms) ? { output_tokens, duration_ms } : undefined;
}

export function statistics(duration: unknown, model: Payload | null | undefined): string {
  const parts: string[] = [];
  if (typeof duration === 'number' && Number.isFinite(duration) && duration >= 0) {
    const seconds = Math.floor(duration / 1000);
    parts.push(seconds >= 60 ? `${Math.floor(seconds / 60)}m ${seconds % 60}s` : `${seconds}s`);
  }
  if (typeof model?.output_tokens === 'number' && model.output_tokens >= 0 && model.duration_ms > 0)
    parts.push(`${(model.output_tokens * 1000 / model.duration_ms).toFixed(1)} tokens/s`);
  return parts.join(' · ');
}
