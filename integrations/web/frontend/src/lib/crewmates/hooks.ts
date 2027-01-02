export type Option = { id: string; name: string };
export type Source = { name: string; sender: string; conversation: string };
export type Hooks = {
  url: string;
  custom: Source[];
  slack: { available: boolean; workspace?: string; channel?: Option; people?: Option[]; replies?: boolean };
};
export type HookAction =
  | { action: 'get' | 'connect' | 'disconnect' }
  | ({ action: 'add' } & Source)
  | { action: 'remove'; name: string }
  | { action: 'options'; channel?: string }
  | { action: 'save'; channel: string; senders: string[]; replies: boolean };
export type HookReply = Hooks & { authorize?: string; secret?: string; channels?: Option[]; people?: Option[] };
export class HookConflict extends Error {}

// Portal credentials and one-time secrets never travel through the daemon or its event stream.
export async function postHook(view: string, id: string, action: HookAction, signal: AbortSignal): Promise<HookReply> {
  const response = await fetch(`/webapp/crewmates/${encodeURIComponent(id)}/hooks`, {
    method: 'POST', mode: 'same-origin', redirect: 'error', cache: 'no-store',
    // The portal's no-referrer default can turn a POST's Origin into null in Firefox.
    referrerPolicy: 'strict-origin',
    headers: { 'Content-Type': 'application/json', 'X-SOS-Managed': view },
    body: JSON.stringify(action), signal: AbortSignal.any([signal, AbortSignal.timeout(40000)]),
  });
  if (response.status === 409) throw new HookConflict();
  if (!response.ok) throw new Error('Webhook request failed.');
  const result = await response.json();
  if (!result?.slack || !Array.isArray(result.custom) || !result.url) throw new Error('Invalid webhook response.');
  return result;
}

export function slackAuthorization(value?: string) {
  const url = new URL(value ?? '');
  if (url.origin !== 'https://slack.com' || url.username || url.password || url.pathname !== '/oauth/v2/authorize')
    throw new Error('Invalid Slack authorization URL.');
  return url.href;
}
