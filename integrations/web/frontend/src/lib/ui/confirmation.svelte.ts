export type Confirmation = { message: string; decision?: 'approve' | 'reject'; resolve: (accepted: boolean) => void };
export const confirmation = $state<{ current: Confirmation | null }>({ current: null });
export function confirmAction(message: string, decision?: Confirmation['decision']): Promise<boolean> {
  // A second click never replaces an unanswered permission decision.
  if (confirmation.current) return Promise.resolve(false);
  return new Promise(resolve => { confirmation.current = { message, decision, resolve }; });
}
export function answerConfirmation(accepted: boolean) {
  const pending = confirmation.current;
  confirmation.current = null;
  pending?.resolve(accepted);
}
