import type { PointerEventHandler } from 'svelte/elements';

// Pointer disclosure should not interrupt an active draft; keyboard focus is native.
export const preserveComposerFocus: PointerEventHandler<HTMLButtonElement> = (event) => {
  if (event.button === 0 && document.activeElement?.matches('textarea[data-composer]')) {
    event.preventDefault();
  }
};
