<script>
  import { onMount, tick } from 'svelte';
  import '@xterm/xterm/css/xterm.css';

  let { status, refresh, onclose } = $props();
  let host;
  let terminal;
  let fit;
  let observer;
  let socket;
  let destroyed = false;
  let phase = $state('idle');
  let message = $state('');

  function sendSize() {
    if (phase === 'open' && socket?.readyState === WebSocket.OPEN) {
      socket.send(JSON.stringify({ cols: terminal.cols, rows: terminal.rows }));
    }
  }

  function sendInput(bytes) {
    if (phase !== 'open' || socket?.readyState !== WebSocket.OPEN) return;
    if (socket.bufferedAmount + bytes.length > 1024 * 1024) {
      message = 'Terminal input is busy. Wait before pasting more text.';
      return;
    }
    for (let offset = 0; offset < bytes.length; offset += 16384) {
      socket.send(bytes.subarray(offset, offset + 16384));
    }
  }

  async function open() {
    phase = 'connecting';
    message = '';
    try {
      if (!terminal) {
        const [{ Terminal }, { FitAddon }] = await Promise.all([import('@xterm/xterm'), import('@xterm/addon-fit')]);
        if (destroyed) return;
        terminal = new Terminal({ cursorBlink: true, scrollback: 1000, theme: { background: '#101820', foreground: '#edf3f6' } });
        fit = new FitAddon();
        terminal.loadAddon(fit);
        terminal.open(host);
        terminal.onData(data => sendInput(new TextEncoder().encode(data)));
        terminal.onBinary(data => sendInput(Uint8Array.from(data, char => char.charCodeAt(0))));
        terminal.onResize(sendSize);
        observer = new ResizeObserver(() => fit.fit());
        observer.observe(host);
        fit.fit();
      } else {
        terminal.reset();
      }
      const url = new URL('/api/terminal', location.href);
      url.protocol = 'wss:';
      const connection = new WebSocket(url);
      socket = connection;
      connection.binaryType = 'arraybuffer';
      connection.onmessage = async event => {
        if (socket !== connection) return;
        if (event.data === 'ready') {
          phase = 'open';
          sendSize();
          await tick();
          if (socket === connection) terminal.focus();
        } else if (event.data instanceof ArrayBuffer) {
          terminal.write(new Uint8Array(event.data));
        }
      };
      connection.onclose = event => {
        if (socket !== connection) return;
        socket = null;
        phase = 'idle';
        message = event.reason || 'Could not connect to the terminal. Refresh your session and try again.';
        onclose();
      };
    } catch {
      phase = 'idle';
      message = 'Could not open the terminal. Try again.';
    }
  }

  async function retry() {
    phase = 'checking';
    message = '';
    try {
      const current = await refresh();
      if (destroyed) return;
      if (current === 'Ready') {
        await open();
        return;
      }
    } catch (error) {
      message = error instanceof TypeError ? 'Could not reach the portal.' : error.message;
    }
    phase = 'idle';
  }

  onMount(() => {
    if (status === 'Ready') open();
    return () => {
      destroyed = true;
      const connection = socket;
      socket = null;
      connection?.close();
      observer?.disconnect();
      terminal?.dispose();
    };
  });
</script>

<section class="terminal-screen" aria-label="Terminal">
  <div class="terminal-viewport" inert={phase !== 'open'} bind:this={host}></div>
  {#if phase !== 'open'}
    <div class="terminal-overlay">
      <div class="card terminal-notice">
        {#if phase === 'connecting' || phase === 'checking'}
          <p role="status">{phase === 'connecting' ? 'Connecting to the daemon…' : 'Checking the daemon…'}</p>
        {:else}
          <div class="card-heading">
            <h2>{status === 'Ready' ? 'Terminal unavailable' : 'Daemon unavailable'}</h2>
          </div>
          <p role="status">{status !== 'Ready' ? 'The daemon is not running.' : message || 'The terminal is ready to reconnect.'}</p>
          {#if status !== 'Ready'}
            <p>Start it from <a href="/" data-sveltekit-reload>Overview</a>, then try again.</p>
          {/if}
          <div class="actions terminal-actions">
            <button class="button" onclick={retry}>Try again</button>
          </div>
        {/if}
      </div>
    </div>
  {:else if message}
    <p class="terminal-message" role="status">{message}</p>
  {/if}
</section>

<style>
  .terminal-screen {
    position: relative;
    height: 100%;
    background: #101820;
    overflow: hidden;
  }
  .terminal-viewport { position: absolute; inset: .75rem; }
  .terminal-overlay { position: absolute; inset: 0; display: grid; place-items: center; padding: 1rem; background: #101820; }
  .terminal-notice { width: min(100%, 22rem); }
  .terminal-actions { justify-content: flex-end; margin-top: 1rem; }
  .terminal-message { position: absolute; bottom: .75rem; right: .75rem; background: #101820; color: white; }
</style>
